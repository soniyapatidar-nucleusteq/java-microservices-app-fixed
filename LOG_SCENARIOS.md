# Log scenarios from real workflows

There are no scenario buttons and no error endpoints. Every log line below comes from one of two
features used the normal way: the **Checkout** card (order-service, which calls inventory-service) and
the **Supplier restock feed** card (inventory-service). Both are on http://localhost:8081.
Scenario 9 also uses the Payment Service, Shipping Service and Customer traffic cards, and takes
inventory-service down in Docker Desktop.

The features have known defects, left in on purpose for the platform to catch. They are listed at the
end of this file and are not marked in the code.

## How each stream is written

| Stream | Who writes it | Layout | What the platform can do with it |
|---|---|---|---|
| Class loggers (`c.e.order.checkout.CheckoutWorkflow`, `StockService`, ...) | application code | standard, with `(File.java:line) method` | a pattern finds the file and line |
| `order-trace` | `WorkflowTrace`, one line per order or checkout step | standard, tagged `{order/OrderApplication:57}` | no rule reads the tag; the model reads some |
| `order-audit` | `CheckoutAudit`, the finance audit trail | standard, names no code | nothing to map |
| supplier reject report | `SupplierFeedImporter`, plain `System.out` | unstructured: no time, no level | nothing to map |
| packing slips | `PackingSlipPrinter` (order), plain `System.out` | no time, no class; errors prefixed `ERROR` | nothing to map (yet) |
| reconciliation progress | `StockReconciliation` (inventory), plain `System.out` | no time, no class; errors prefixed `ERROR` | nothing to map (yet) |
| low stock | `StockService` and `SupplierFeedImporter` (inventory), plain `System.out` | no time, no class | nothing to map (yet) |
| call tracker | the third-party `call-tracker` jar, after every function (scenario 8) | unstructured prints plus one standard line naming `CallTracker.java` | its source is not in the repo |

## The scenarios

Open the platform afterwards: Java Microservice project, Observability, **Log Status** tab (allow about 30 s).

### 1. Standard logs resolved through pattern / rule
Place any checkout in the **Checkout** card, e.g. customer `acme-corp`, coupon `WELCOME10`, 2 x Laptop.
```
... INFO ... c.e.order.checkout.CheckoutWorkflow : (CheckoutWorkflow.java:56) run - Checkout 1 started for acme-corp: 1 lines, 2 units
... INFO ... com.example.inventory.StockService  : (StockService.java:37) reserve - Reserved 2 x 'Laptop' for checkout 1, 8 left
```
The source-path rule reads `CheckoutWorkflow.java:56`; the line maps to `CheckoutWorkflow.run`.

### 2. Standard logs resolved through the model
Place or cancel an order directly in the **Order Service** card (the Order and Cancel buttons,
`POST` / `DELETE /api/orders`). Each writes an `order-trace` line:
```
... INFO ... order-trace : {order/OrderApplication:57} place-order order=12 units=1 outcome=ok
... INFO ... order-trace : {order/OrderApplication:71} cancel-order order=12 units=1 outcome=ok
```
`order/OrderApplication:57` has no file extension and is glued to `/`, so neither the rules nor the
name scan see it. The model reads it as a FILE_LINE, which maps to `OrderApplication.create` / `delete`.

Two things about the model this scenario depends on, both measured:
- It reads the tag reliably only for class names it saw in training (`OrderApplication` is one) and,
  even then, the line number moves its confidence (`:57` reads at 0.93, `:62` not at all). That is why
  the checkout's own trace lines (scenario 3) are not read.
- It runs once per Drain template, on the template's first line, and later lines reuse that reading.
  Drain folds every 4-word INFO message from a Spring service into one catch-all template, which the
  checkout trace lines (4 words) fall into and whose reading is empty. Direct-order lines carry a 5th
  field, `units=`, so they start their own template, whose first line the model reads.

### 3. Standard logs, right structure, resolved by neither
Every checkout writes two kinds:

The `order-trace` steps of a checkout:
```
... INFO ... order-trace : {checkout/CheckoutWorkflow:65} step=reserve-stock checkout=1 outcome=ok
```
Same layout and same tag shape as scenario 2, and it names a real class and line, yet nothing resolves
it: no rule reads the tag, and the model does not recognise `CheckoutWorkflow` (it only labels the few
class names it saw in training, such as `OrderApplication`). This is a gap in the model, not in the line.

The `order-audit` trail:
```
... INFO ... order-audit : checkout 1 confirmed for customer acme-corp: 2 units, charged 2332.80 USD
... WARN ... order-audit : checkout 2 invoice check failed: charged 184.65 USD, invoice says 194.37 USD
```
Timestamp, level, thread and logger are all there, but nothing in the line names code. The WARN is a
real symptom of defect B (below), which the platform cannot tie to code. To get it: basket of
3 x Wireless Mouse + 2 x USB-C Hub, no coupon.

### 4. Unstructured logs resolved by neither
Import a supplier feed whose prices use a decimal comma (supplier `acme-wholesale`):
```
name;quantity;unitPrice
Wireless Mouse;20;27.50
Desk Lamp;12;18,90
Laptop Stand;10;31,00
```
The reject report goes to stdout with no time or level:
```
feed acme-wholesale row 3 rejected: Desk Lamp;12;18,90
feed acme-wholesale: 4 rows read, 2 imported, 2 rejected
```

### 5. Incidents caused by code errors
Each is a bug in our own code, reached through normal use. The platform opens an Incident (and a ticket)
and links it (CAUSED_BY) to the method that threw, read from the innermost frame of our code in the
stack trace, not to the code that caught and logged the error.

| Do this | Exception | Incident's root cause |
|---|---|---|
| **Checkout** with coupon `SUMMER25` (any code not in the price list) | `NullPointerException` | `PricingEngine.couponDiscount` (defect A) |
| **Checkout** a basket of 15 units or more, e.g. 10 x Wireless Mouse + 6 x USB-C Hub | `ArrayIndexOutOfBoundsException: Index 3 out of bounds for length 3` | `PricingEngine.volumeRate` (defect D) |
| **Supplier restock feed** whose header calls the price column `price`: `name;quantity;price` then `Wireless Mouse;20;27.50` | `ArrayIndexOutOfBoundsException: Index -1 out of bounds for length 3` | `SupplierFeedImporter.importFeed` (defect E) |
| **Customer summary** for a customer with no confirmed checkout (e.g. `initech` after the coupon failure, or any new name) | `ArithmeticException: / by zero` | `CustomerSummary.of` (defect F) |

In each case the first ERROR line is logged by the code that caught the error
(`CheckoutController.failed`, or Spring's own dispatcher), and the trace follows it. The Incident must
point past that line to where the trace says the error was raised.

For contrast, two errors that are not code faults:
- **Infrastructure:** load the dashboard, run `docker compose stop inventory-service`, then place a
  checkout from the open page. `InventoryUnavailableException` / `UnknownHostException`: the Incident's
  cause is the `inventory-service` service, and its trace is where it surfaced. Restart with
  `docker compose start inventory-service`.
- **Handled business outcome:** a checkout for more units than are in stock (e.g. 99 x 27-inch Monitor)
  is a WARN: it resolves through pattern but opens no Incident.

### 6. Print statements (no timestamp, no class or file name)
Several parts of the code print straight to the console with `System.out.println`, for the people
who read it: the warehouse dock (packing slips), the buyers (low stock), the stock team
(reconciliation). The lines carry no timestamp, logger, class or file. Errors are written with an
`ERROR` prefix, which makes them errors (and so Incidents) for the platform; the format is
`partial` (a level word, no time) or `unstructured` (neither).

**Without an error** (no Incident):

| Do this | Lines | Printed by |
|---|---|---|
| Any **Checkout** | `slip 1 for acme-corp: 2 x Laptop, 1 x USB-C Hub` / `slip 1 pick 2 x Laptop from bin A-01` / `slip 1 sent to dock-2` | `PackingSlipPrinter.print` (order-service) |
| **Checkout** that leaves an item under 5 units, e.g. 6 x Laptop | `low stock: Laptop has 2 left (reorder at 5)` | `StockService.lowStock` (inventory-service) |
| **Supplier feed** delivering too few to reach 5, e.g. `Laptop;1;1150.00` | `low stock: Laptop has 3 left (reorder at 5)` (same wording, **another file**) | `SupplierFeedImporter.lowStock` (inventory-service) |
| **Run reconciliation** | `reconcile run 1 pass 2: 0 of 10 items checked, 10 retrying` / `reconcile run 1 cancelled in pass 3, 0 of 10 items checked` | `StockReconciliation` (inventory-service) |

**With an error** (each opens an Incident; do one at a time, a few seconds apart, as error lines
without a time of their own that arrive together are read as one error):

| Do this | Line | Printed by |
|---|---|---|
| **Supplier feed** adding a new product, e.g. `name;quantity;unitPrice` / `Desk Lamp;12;18.90`, then **Checkout** 2 x Desk Lamp | `ERROR slip 5: no bin location for Desk Lamp, slip held` (defect G) | `PackingSlipPrinter.print` (order-service) |
| Then delete Desk Lamp in the Inventory list and click **Reprint slip** on that checkout | `ERROR lookup failed for item 11` | `PackingSlipPrinter.lookupFailed` (order-service) |

### 7. Database connection exhaustion (RCA and blast radius)
The shop has **one database connection for the whole system**. Both services reach Postgres
(`postgres`, database `shop`) only through **PgBouncer** (`pgbouncer` in docker-compose), which holds
that single server connection and lends it to one transaction at a time (`pool_mode = transaction`,
`default_pool_size = 1`, `max_db_connections = 1`). A query that waits more than 5 s for it is refused
(`query_wait_timeout = 5`). Postgres sees exactly one session: PgBouncer's.

1. **Stock reconciliation** card: **Run reconciliation**. The run holds the transaction (and so the
   system's only database connection) for its whole run, its read-only snapshot, while its 4 worker
   threads each need the connection for their ledger check: they wait 5 s, are refused and retried,
   pass after pass (defect H). The run never finishes.
2. While it runs, **every database call of both services** fails after 5 s:
   - inventory-service: the Inventory list, reserve stock, supplier feed;
   - order-service: the orders list, recent checkouts, customer summary, direct orders, checkout.
   Logs: `pgbouncer` says `pooler error: query_wait_timeout` and `closing because: query_wait_timeout`;
   both services log `FATAL: query_wait_timeout`, `This connection has been closed` and their client
   pools (`inventory-pool` / `order-pool`) timing out behind the refused queries. These are standard
   logs: after each pass `StockReconciliation` logs `Reconciliation run N pass P: ledger check failed
   for 10 of 10 items, retrying them` (ERROR) with the first failure's stack trace, whose own frame is
   `StockReconciliation.lambda$checkAll` (the worker's ledger query).
3. **Cancel reconciliation**: the workers are stopped, the run's transaction is rolled back and the
   connection returned; the next request of either service works at once. The workers still waiting
   are interrupted, and Hibernate logs `inventory-pool - Interrupted during connection acquisition`
   (ERROR), so cancelling opens one small Incident of its own.

In the code graph both services depend on one database node, `database:postgresql://pgbouncer:6432/shop`
(named by the address the services connect to), and on `service:pgbouncer`, which depends on
`service:postgres`. What the platform shows today (its current rules, not the app): each service's
Incident is caused by that service itself; nothing yet joins them at the shared connection.

### 8. Logs from a third-party library (no source in this repo)
Both services use `call-tracker`, a library that comes to us as a jar only:
`<service>/libs/call-tracker-1.0.jar`, declared in each `pom.xml`. Its source is not in this repo.
`CallTrackerAspect` in each service calls `CallTracker.record()` after every public method of the
service's controllers, services and components. It skips the reconciliation status the dashboard polls,
`WorkflowTrace` and the metrics endpoint.

Use the shop as usual. A checkout alone makes about 12 calls in order-service and 7 in inventory-service.

| Line | Layout | When |
|---|---|---|
| `call recorded, 12 so far` | unstructured: no time, level or class | after every call |
| `checkpoint saved after 15 calls` | unstructured | every 5th call |
| `... INFO ... com.vendor.calltracker.CallTracker : (CallTracker.java:23) record - Checkpoint 3 written, 15 calls tracked` | standard, but names a class and file that are not in this repo | every 5th call |

The only sign of the library in this repo is the `call-tracker` dependency in each `pom.xml`. The question for the platform is
whether it can tell that these lines come from that library, and not from this repo's code. That matters
most for the unstructured lines, which name nothing.

### 9. inventory-service goes down: three cases
One customer order goes through four services, in the order of the dashboard's cards
(http://localhost:8081): **Inventory Service** (check the stock), **Order Service** (Checkout: place the
order), **Payment Service** (take the payment) and **Shipping Service** (book the delivery).

```
Payment Service --> Order Service --> Inventory Service <-- Shipping Service
 (asks what the        (reserves                             (finds each item's
  order costs)          the stock)                            warehouse bin)
```

The load generator plays the shop's other customers all the time; the **Customer traffic** card shows what
they saw in the last minute. Inventory Service is taken down in Docker Desktop (Containers,
`java-microservices-app-fixed`, `inventory-service`): **Stop** is a crash, **Pause** is a hang (it takes
connections but never answers). Keep the dashboard open while it is down: the page is served by
inventory-service, so a reload fails until it is back.

| Case | Resilience4j checkboxes (Order Service, Shipping Service) | Docker Desktop | Place order | Take payment | Book shipment |
|---|---|---|---|---|---|
| A | off | **Stop** | fails: inventory-service not reachable | fails: the order could not be placed | fails: inventory-service not reachable |
| B | off | **Pause** | no answer; Order Service runs out of request threads | fails: Order Service does not answer | no answer |
| C | on | **Pause** | accepted as `PENDING` | works | `QUEUED` |

**Before every case** (everything works)
1. Docker Desktop: inventory-service is running. Dashboard: on the Customer traffic card click **Start customers**
   (the customers stay stopped until you do) and wait until it shows calls with no failures.
2. Order Service and Shipping Service cards: set the **Resilience4j on calls to inventory-service**
   checkboxes for the case. Unticked, the badge reads `off: no timeout`; ticked, `circuit breaker CLOSED`.
3. Inventory Service: **Check stock**. Green banner: `inventory-service: 11 items in stock, ...`.
4. Order Service, Checkout: customer `demo-customer`, **Add to basket** 1 x Wireless Mouse, **Place order**.
   Green banner `Checkout #N confirmed: $32.39 ...`; it shows under **Your checkouts**.
5. Payment Service: checkout #N is selected. **Take payment**: `Payment #P captured for checkout #N ...`.
6. Shipping Service: checkout #N is selected. Address `12 Harbour Road`, **Book shipment**:
   `Shipment #S booked for checkout #N to 12 Harbour Road: B-02: 1 x Wireless Mouse`.

**Case A: Inventory Service crashes (Stop), no Resilience4j**
1. Docker Desktop: **Stop** inventory-service.
2. Inventory Service: **Check stock**. Red banner: `No answer from inventory-service (/api/items): it is down or restarting`.
3. Order Service: place the same order again. After a few seconds of retries, red banner:
   `HTTP 503 - The order could not be placed: inventory-service not reachable. Please try again shortly.`
   Your checkouts shows it `FAILED - inventory-service not reachable`; the Payment and Shipping cards
   select it.
4. Payment Service: **Take payment**. Red banner:
   `HTTP 422 - Payment failed: the order for checkout #N could not be placed`.
5. Shipping Service: **Book shipment**. Red banner:
   `HTTP 503 - The shipment could not be booked: inventory-service not reachable. Please try again shortly.`
6. Customer traffic: checkouts and shipments fail (`HTTP 503: ... inventory-service not reachable`).
   Payments for orders placed before the crash still go through: Order Service itself keeps answering.
7. Docker Desktop: **Start** inventory-service. After about 30 s, **Check stock** works again.

Logs (each failing call: three WARN retries, then one ERROR with the stack trace, caused by
`UnknownHostException: inventory-service`, or `Connect timed out` in the first seconds):

| Service | Line |
|---|---|
| order-service | WARN `InventoryClient` `inventory-service is not reachable to reserve item 5 (attempt 1/3): UnknownHostException: inventory-service` |
| order-service | ERROR `CheckoutWorkflow` `Checkout 1585 could not be placed, failed at reserve-stock: inventory-service is not reachable: could not reserve item 5 after 3 attempts (UnknownHostException: inventory-service)` |
| order-service | `order-audit` `checkout 1585 cancelled for customer demo-customer: inventory-service not reachable` |
| payment-service | ERROR `PaymentService` `Payment for checkout 1585 failed: the order could not be placed` |
| shipping-service | WARN `InventoryClient` `inventory-service is not reachable to look up item 5 (attempt 1/3): UnknownHostException: inventory-service` |
| shipping-service | ERROR `ShippingService` `Shipment for checkout 1585 not booked: inventory-service is not reachable: could not look up item 5 after 3 attempts (UnknownHostException: inventory-service)` |

**Case B: Inventory Service hangs (Pause), no Resilience4j**
Do steps 1-4 of *Before every case*, but do not pay for the order yet.
1. Docker Desktop: **Pause** inventory-service.
2. Customer traffic: within 30-60 s checkouts, payments and shipments all fail. Order Service and
   Shipping Service call inventory-service with no read timeout, so every call waits for ever and holds
   one of their 16 request threads. Once Order Service has none left, it answers nothing at all, not even
   the questions Payment Service asks it. The Order Service and Shipping Service badges turn
   `service not answering`.
3. Order Service: place an order. After 10 s, red banner `POST .../api/checkout: no answer within 10 s`.
4. Payment Service: take the payment for the order from step 4 of *Before every case*. Red banner:
   `HTTP 503 - Payment failed: order-service did not answer within 3 s. Please try again shortly.`
5. Shipping Service: **Book shipment**. After 10 s: `POST .../api/shipments: no answer within 10 s`.
6. Docker Desktop: **Resume** inventory-service. The waiting calls are answered and everything works
   again within about a minute.

Logs: while the threads wait, Order Service and Shipping Service log no error of their own. Tomcat's
stuck-thread detector reports them every 10 s, with each stuck thread's stack trace (in `InventoryClient`,
reading the answer from inventory-service):

| Service | Line |
|---|---|
| order-service | WARN `o.a.c.valves.StuckThreadDetectionValve` `Thread [http-nio-8082-exec-1] (id=[33]) has been active for [14,255] milliseconds (since [...]) to serve the same request for [http://order-service:8082/api/checkout] and may be stuck (configured threshold for this StuckThreadDetectionValve is [10] seconds). There is/are [N] thread(s) in total that are monitored by this Valve and may be stuck.` |
| shipping-service | WARN `o.a.c.valves.StuckThreadDetectionValve` the same, for `http://shipping-service:8084/api/shipments` |
| payment-service | ERROR `PaymentService` `Payment for checkout 117 failed: order-service did not answer within 3 s about checkout 117` (`SocketTimeoutException: Read timed out`) |

**Case C: Inventory Service hangs (Pause), with Resilience4j**
1. Tick both **Resilience4j on calls to inventory-service** checkboxes. Badges: `circuit breaker CLOSED`.
   Do *Before every case*.
2. Docker Desktop: **Pause** inventory-service.
3. Customer traffic: no failures. Checkouts and shipments move to the **Fallback (202)** column; payments
   stay OK. Within about 10 s both badges turn `circuit breaker OPEN`: calls to inventory-service now fail
   at once, without waiting.
4. Order Service: place an order. Green banner:
   `Checkout #N accepted as PENDING (waiting for inventory-service): $32.39 from the last known prices`.
5. Payment Service: **Take payment**. Green banner: `Payment #P captured for checkout #N: $32.39 from demo-customer (order PENDING)`.
6. Shipping Service: **Book shipment**. Green banner:
   `Shipment #S for checkout #N QUEUED: it is booked when inventory-service answers again`.
7. Docker Desktop: **Resume** inventory-service. Within about 30 s the badges go `HALF_OPEN`, then
   `CLOSED`; the order turns `CONFIRMED` and the shipment gets its pick list (both lists refresh on
   their own).
8. Untick both checkboxes to go back to cases A and B.

Logs: no ERROR in any service; the fallbacks are WARN:

| Service | Line |
|---|---|
| order-service, shipping-service | WARN `InventoryClient` `Circuit breaker 'inventory' moved from CLOSED to OPEN` (later `OPEN to HALF_OPEN`, `HALF_OPEN to CLOSED`) |
| order-service | WARN `CheckoutWorkflow` `Checkout N accepted as PENDING (fallback), total 32.39 from the last known prices: circuit breaker 'inventory' is OPEN, inventory-service was not called to reserve item 5. Its stock is reserved when inventory-service answers again` |
| shipping-service | WARN `ShippingService` `Shipment S for checkout N QUEUED (fallback): circuit breaker 'inventory' is OPEN, inventory-service was not called to look up item 5. It is booked when inventory-service answers again` |
| payment-service | INFO `PaymentService` `Payment P captured for checkout N: 32.39 from demo-customer (order PENDING)` |
| order-service | INFO `PendingCheckouts` `Checkout N confirmed after waiting for inventory-service` (after Resume) |

## Known defects (left in on purpose)

| | Where | What is wrong | What shows it |
|---|---|---|---|
| A | `PricingEngine.couponDiscount` | An unknown coupon code is not rejected: `PERCENT_OFF.get(code)` returns null and unboxing it throws. The customer gets a 500 instead of "coupon not accepted". | ERROR + stack trace, Incident (scenario 5) |
| B | `PricingEngine.quote` | The volume discount tier is chosen from the units in the whole basket, but the price list gives it per basket line. 3 + 2 units get 5% off that they should not. | `order-audit` "invoice check failed" WARN (scenario 3) |
| C | `SupplierFeedImporter.importFeed` | Prices are parsed with `Double.parseDouble`, so a decimal comma (`18,90`) is rejected and the delivery never reaches the shelf. | the reject report on stdout (scenario 4) |
| D | `PricingEngine.volumeRate` | The tier index is capped at `VOLUME_TIERS.size()` instead of `size() - 1`, so 15 or more units asks for tier 3 of a 3-tier list. | Incident (scenario 5) |
| E | `SupplierFeedImporter.importFeed` | Columns are found by their header name, and a missing one (`price` instead of `unitPrice`) is not checked: its index is -1. | Incident (scenario 5) |
| F | `CustomerSummary.of` | The average basket divides by the number of confirmed checkouts, which is 0 for a customer who has none. | Incident (scenario 5) |
| G | `SupplierFeedImporter.importFeed` | A product a supplier feed creates gets no warehouse bin, so its packing slip is held at the dock. | `ERROR slip N: no bin location ...` print (scenario 6) |
| H | `StockReconciliation.checkAll` | The run keeps one transaction (and so the system's only database connection) open while it waits for workers that each need it; failed checks are retried without limit. | every database call of both services fails (scenario 7) |
