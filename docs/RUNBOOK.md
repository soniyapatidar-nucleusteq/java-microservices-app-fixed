# Runbook: Shop service incidents (inventory-service, order-service, payment-service, shipping-service)

This runbook is for on-call engineers handling incidents in the shop system: how to recognise each incident seen in inventory-service, order-service, payment-service, shipping-service and their database, what it affects, what causes it, and how to recover. Each ends with a drill to reproduce it in a test environment.

| | |
|---|---|
| **Services** | `inventory-service` (8081), `order-service` (8082), `payment-service` (8083), `shipping-service` (8084), `loadgenerator` (8085, simulated customers), `pgbouncer` (6432, internal), `postgres` (5432, internal) |
| **Applies to** | Branch `main`, deployed with `docker compose` |
| **Last reviewed** | 2026-12-01 |
| **Related** | [Architecture overview](DESIGN.md) · [API contracts and service dependencies](API_CONTRACTS.md) · [Log scenarios](../LOG_SCENARIOS.md) |

Run the commands from the repository root (where `docker-compose.yml` is). Replace `localhost` with
the server's host name when you are not on it. **Drills are for test environments only.** They
create real checkouts, change stock, or take the system down.

---

## 1. Before you start

| Component | Compose service | Port | Depends on |
|---|---|---|---|
| Dashboard and inventory API | `inventory-service` | 8081 | pgbouncer |
| Orders and checkout API | `order-service` | 8082 | pgbouncer, inventory-service |
| Payments API | `payment-service` | 8083 | pgbouncer, order-service |
| Shipments API | `shipping-service` | 8084 | pgbouncer, inventory-service |
| Simulated customers | `loadgenerator` | 8085 | order-service, payment-service, shipping-service, inventory-service |
| Connection pooler | `pgbouncer` | 6432 (internal) | postgres |
| Database `shop` | `postgres` | 5432 (internal) | n/a |

**Things to know**

- There is **one database connection for the whole system**. PgBouncer lends it to one transaction
  at a time. Anything that holds it stops every service, and a request that waits more than 5 s for
  it is refused.
- Checkout calls inventory-service for every basket line. The dashboard page is served by
  inventory-service.
- Every shipment looks each item up in inventory-service too. Every payment asks order-service what
  the checkout costs (3 s timeout), so payments stop when order-service stops answering.
- order-service and shipping-service each have **16 request threads**. Their calls to
  inventory-service run in one of two modes, switched from the dashboard's checkboxes (or the settings
  endpoints below); a restart goes back to `INVENTORY_RESILIENCE4J` (default `false`):
  - off: no read timeout. If inventory-service hangs, every call waits for ever and holds a thread.
  - on (Resilience4j): 2 s timeout and circuit breaker `inventory`; checkouts are accepted as
    `PENDING` and shipments `QUEUED` while inventory-service is unavailable, and finished later.
- `loadgenerator` sends simulated customer traffic all the time (checkouts, payments, shipments,
  supplier restocks). The dashboard's **Customer traffic** card shows what it saw in the last minute,
  and stops / starts it.
- **Never run `docker compose down`** on a live system. Postgres has no volume, and `down` deletes
  all data.

**Health check**

```bash
docker compose ps                                     # all seven up, postgres "healthy"
curl -s -o /dev/null -w "inventory %{http_code} in %{time_total}s\n" http://localhost:8081/api/items
curl -s -o /dev/null -w "orders    %{http_code} in %{time_total}s\n" http://localhost:8082/api/orders
curl -s -o /dev/null -w "payments  %{http_code} in %{time_total}s\n" http://localhost:8083/api/payments
curl -s -o /dev/null -w "shipments %{http_code} in %{time_total}s\n" http://localhost:8084/api/shipments
curl -s -m 5 http://localhost:8082/actuator/health; echo   # {"status":"UP"}; no answer = no free request thread
curl -s http://localhost:8083/actuator/health; echo   # {"status":"UP"}; does not cover order-service
curl -s -m 5 http://localhost:8084/actuator/health; echo   # {"status":"UP"}; does not cover inventory-service
curl -s http://localhost:8082/api/checkout/settings; echo    # {"resilience4j":false,"circuitBreaker":"CLOSED"}
curl -s http://localhost:8084/api/shipments/settings; echo   # same, for shipping-service
curl -s http://localhost:8085/api/traffic; echo              # simulated customers: last minute, per call
curl -s http://localhost:8081/api/reconciliation; echo
docker compose logs --since 15m order-service inventory-service payment-service shipping-service | grep -E " ERROR |^ERROR"
docker compose logs --since 15m order-service shipping-service | grep "may be stuck"
docker compose logs --since 15m pgbouncer | grep -E "query_wait_timeout|closing because"
```

**Database access for diagnosis.** This connects straight to Postgres and bypasses PgBouncer, so it
works even while PgBouncer's connection is held:
`docker compose exec postgres psql -U shop -d shop`

## 2. Incident catalogue

| § | Incident | Seen in | Type | Severity | Where the cause is |
|---|---|---|---|---|---|
| 3.1 | Database connection exhausted during stock reconciliation | inventory-service, order-service, pgbouncer | Application | Critical | `StockReconciliation.checkAll` |
| 3.2 | Connection acquisition interrupted when reconciliation is cancelled | inventory-service | Follow-on of 3.1 | Low | `StockReconciliation.cancel` (expected) |
| 3.3 | inventory-service unavailable: checkout `503` | order-service, shipping-service, payment-service (`422` for the failed order) | Infrastructure | High | `service:inventory-service` |
| 3.4 | Postgres starting up | postgres, all four shop services | Infrastructure | High (transient) | `service:postgres` |
| 3.5 | Supplier feed `500`: header without `unitPrice` | inventory-service | Application | Medium | `SupplierFeedImporter.importFeed` |
| 3.6 | Packing slip held: no bin location | order-service | Application / data | Medium | Items created without a bin (`SupplierFeedImporter.importFeed`) |
| 3.7 | Packing slip look-up failed: item deleted | order-service, inventory-service | Data | Low | Item deleted while orders still reference it |
| 3.8 | Checkout `500`: request body is not valid JSON | order-service | Client / application | Low | `CheckoutRequest`, `CheckoutController.failed` |
| 3.9 | Checkout `500`: unknown coupon code | order-service | Application | High | `PricingEngine.couponDiscount` |
| 3.10 | Checkout `500`: basket of 15 units or more | order-service | Application | High | `PricingEngine.volumeRate` |
| 3.11 | Customer summary `500` | order-service | Application | Low | `CustomerSummary.of` |
| 3.12 | inventory-service hangs: order-service and shipping-service stop answering | order-service, shipping-service, payment-service | Infrastructure, worsened by configuration | Critical | `service:inventory-service`; no read timeout while Resilience4j is off |

Stock left reserved after a failed checkout is handled in §4. Warnings that need no incident
response are in §5.

## 3. Incidents

### 3.1 Database connection exhausted during stock reconciliation

**What you see**
- Requests to **every** service take about 5 s and then fail. The `/actuator/health` of order-service, payment-service and shipping-service is `DOWN`.
- inventory-service, on the reconciliation worker threads (`reconcile-{run}-worker-{n}`):
  ```
  ERROR ... [cile-1-worker-4] o.h.engine.jdbc.spi.SqlExceptionHelper : ... logExceptions - FATAL: query_wait_timeout
  ERROR ... [cile-1-worker-4] o.h.engine.jdbc.spi.SqlExceptionHelper : ... logExceptions - inventory-pool - Connection is not available, request timed out after 5020ms.
  ERROR ... [cile-1-worker-4] o.h.engine.jdbc.spi.SqlExceptionHelper : ... logExceptions - This connection has been closed.
  ERROR ... c.e.inventory.StockReconciliation : Reconciliation run 1 pass 2: ledger check failed for 10 of 10 items, retrying them
  ```
  The console shows `reconcile run 1 pass 3: 0 of 10 items checked, 10 retrying`. The pass number
  keeps rising, and `checked` stays at 0.
- order-service, on request threads:
  ```
  ERROR ... [nio-8082-exec-2] o.h.engine.jdbc.spi.SqlExceptionHelper : ... logExceptions - order-pool - Connection is not available, request timed out after 5000ms.
  ERROR ... [nio-8082-exec-2] o.h.engine.jdbc.spi.SqlExceptionHelper : ... logExceptions - An I/O error occurred while sending to the backend.
  ```
- pgbouncer: `pooler error: query_wait_timeout` and `closing because: query_wait_timeout`.
- Observability platform: several incidents at once on both services, e.g. "Pool or limit
  exhausted", "Psql exception", "Database connection closed", "SQL backend I/O error", "Failure".
  They are all this one incident.

**Impact:** every database call of every service fails: inventory list, reservations, supplier
feeds, order list, checkout, customer summary, payments, shipments. It lasts until the run is cancelled.
See [API_CONTRACTS.md §9.3](API_CONTRACTS.md#93-database-path-unavailable-or-saturated).

**Cause:** `StockReconciliation.coordinate` runs `StockReconciliation.checkAll` inside one read-only
transaction, which holds PgBouncer's only server connection for the whole run. `checkAll` hands each
item's ledger query (`StockMovementRepository.ledgerStock`) to 4 worker threads. Each worker needs a
connection of its own, so it waits 5 s, is refused, and the item is retried in the next pass, with no
limit on passes. The run never finishes, and every other request in every service queues behind it.

**Confirm:** `curl -s http://localhost:8081/api/reconciliation` shows `"state":"running"` with
`retrying` equal to `items`. In `psql`, PgBouncer's session is `idle in transaction` with an old
`xact_start`:
`select pid, state, now() - xact_start as xact_age from pg_stat_activity where datname = 'shop' and backend_type = 'client backend';`

**Mitigate**
1. Cancel the run: `curl -s -X POST http://localhost:8081/api/reconciliation/cancel`
2. Expect a burst of `inventory-pool - Interrupted during connection acquisition` errors as the workers stop (§3.2).
3. Check that all services answer again within a second (health check, §1).
4. Do not start another reconciliation until the fix is deployed.

**Fix (code, inventory-service):** in `StockReconciliation.checkAll`, run the ledger checks without
holding the snapshot transaction while the workers wait, and stop after a fixed number of passes.

**Verify:** all four APIs answer `200` in under a second. No new `query_wait_timeout` in
`docker compose logs --since 2m pgbouncer`. Health is `UP`.

**Drill**
```bash
curl -s -X POST http://localhost:8081/api/reconciliation/start; echo
sleep 10
curl -s -o /dev/null -w "orders %{http_code} in %{time_total}s\n" http://localhost:8082/api/orders   # ~5 s, then 500
curl -s http://localhost:8081/api/reconciliation; echo                                             # running, 10 retrying
curl -s -X POST http://localhost:8081/api/reconciliation/cancel; echo                              # ends the drill
```

### 3.2 Connection acquisition interrupted when reconciliation is cancelled

**What you see:** right after a reconciliation is cancelled, inventory-service logs, once per
worker thread:
```
ERROR ... [cile-1-worker-1] o.h.engine.jdbc.spi.SqlExceptionHelper : ... logExceptions - inventory-pool - Interrupted during connection acquisition
```
The console says `reconcile run 1 cancelled in pass 3, 0 of 10 items checked`. The observability
platform opens a small incident on inventory-service ("JDBC pool acquisition interrupted").

**Impact:** none. The workers were waiting for a connection when the cancel interrupted them.

**Cause:** `StockReconciliation.cancel` stops the worker pool (`shutdownNow`), which interrupts the
workers' waits for a connection.

**Mitigate:** none. Close the incident with the parent incident (§3.1).

**Drill:** the drill in §3.1. The cancel produces these lines.

### 3.3 inventory-service unavailable: checkout `503`

**What you see**
- Checkout answers `503` with the id of the checkout it recorded as `FAILED`:
  `{"status":503,"message":"The order could not be placed: inventory-service not reachable. Please try again shortly.","checkout":1585,...}`.
- order-service, three times per call, then once:
  ```
  WARN  ... c.e.order.checkout.InventoryClient : (InventoryClient.java:157) call - inventory-service is not reachable to reserve item 5 (attempt 1/3): UnknownHostException: inventory-service
  ERROR ... c.e.order.checkout.CheckoutWorkflow : (CheckoutWorkflow.java:113) process - Checkout 1585 could not be placed, failed at reserve-stock: inventory-service is not reachable: could not reserve item 5 after 3 attempts (UnknownHostException: inventory-service)
  ```
  with `InventoryUnavailableException` caused by `UnknownHostException` (container stopped) or, in
  the first seconds after the stop, `SocketTimeoutException: Connect timed out`.
- `order-audit`: `checkout 1585 cancelled for customer demo-customer: inventory-service not reachable`.
  The checkout shows `FAILED - inventory-service not reachable`.
- The dashboard at `:8081` does not load. On a page that is already open, **Check stock** says
  `No answer from inventory-service (/api/items): it is down or restarting`; the Order, Payment and
  Shipping cards still work.
- **Book shipment** answers `503`: "The shipment could not be booked: inventory-service not reachable.
  Please try again shortly." shipping-service logs three WARN lines per call, then an ERROR with the
  stack trace:
  ```
  WARN  ... com.example.shipping.InventoryClient : ... call - inventory-service is not reachable to look up item 5 (attempt 1/3): UnknownHostException: inventory-service
  ERROR ... com.example.shipping.ShippingService : ... locate - Shipment for checkout 1585 not booked: inventory-service is not reachable: could not look up item 5 after 3 attempts (UnknownHostException: inventory-service)
  ```
- **Take payment** for the checkout that failed answers `422`: "Payment failed: the order for
  checkout 1585 could not be placed", and payment-service logs:
  ```
  ERROR ... com.example.payment.PaymentService : ... capture - Payment for checkout 1585 failed: the order could not be placed
  ```
  Payments of checkouts confirmed before the outage go through: payment-service only asks
  order-service, which keeps answering.
- Customer traffic card: checkouts and shipments fail (`HTTP 503: ... inventory-service not
  reachable`), payments do not. order-service, payment-service and shipping-service
  `/actuator/health` stay `UP`.

**Impact:** no checkouts, no packing slips and no shipments; the checkouts placed meanwhile are
`FAILED` and cannot be paid. No inventory, supplier feed or reconciliation actions. Order lists,
direct orders, checkout history, payments of earlier checkouts and the payment and shipment lists
still work ([API_CONTRACTS.md §9.1](API_CONTRACTS.md#91-inventory-service-unavailable)).

**Cause:** infrastructure. inventory-service is stopped, crashed or restarting, or its name does not
resolve on the compose network. `InventoryClient.call` (order-service, shipping-service) is only where
it surfaces. The code is not at fault. If inventory-service is running but does not answer, see §3.12.

**Mitigate**
5. `docker compose ps inventory-service`. If it exited, read `docker compose logs --tail 200 inventory-service` (look for `OutOfMemoryError`, `Killed`, `APPLICATION FAILED TO START`). If it shows `(Paused)` or runs but does not answer, go to §3.12.
6. Start it: `docker compose start inventory-service` (or `docker compose up -d inventory-service`).
7. If it runs but cannot be reached: `docker compose exec order-service getent hosts inventory-service` must print an address.
8. Once it is back, check for stock left reserved by checkouts that failed part-way (§4). Shipments refused with `503` and payments refused with `422` were not saved and need no clean-up; the `FAILED` checkouts must be placed again.

**Verify:** `/api/items` answers `200`. A checkout returns `201`, and so do its payment and shipment.
No new `inventory-service is not reachable` lines; the Customer traffic card shows no failures.

**Drill**
```bash
docker compose stop inventory-service
curl -s -X POST http://localhost:8082/api/checkout -H "Content-Type: application/json" \
  -d '{"customer":"demo-customer","lines":[{"itemId":5,"quantity":1}]}'; echo   # 503 after ~1.5-6 s, with "checkout"
docker compose start inventory-service
```

The same outage from the dashboard, with the payment and the shipment, is case A of scenario 9 in
[LOG_SCENARIOS.md](../LOG_SCENARIOS.md#9-inventory-service-goes-down-three-cases).

### 3.4 Postgres starting up

**What you see**
- postgres: `FATAL:  the database system is starting up`.
- Requests to all services fail for the few seconds Postgres takes to start. The services' errors
  look like §3.1 (`An I/O error occurred while sending to the backend`, `This connection has been closed`).
- Observability platform: an incident on `postgres` ("Unavailable").

**Impact:** every service fails every database call until Postgres accepts connections. Usually a
few seconds.

**Cause:** infrastructure. Postgres was restarted (host reboot, `docker compose restart postgres`,
a fresh `up`) while the services were taking traffic.

**Mitigate**
9. Wait for `docker compose ps postgres` to show `healthy`. The services reconnect on their own.
10. If Postgres came back **empty** (its container was recreated), restart the four services so they recreate their tables (inventory-service and order-service also re-seed their data): `docker compose restart inventory-service order-service payment-service shipping-service`. The restart sets the Resilience4j switches of order-service and shipping-service back to `INVENTORY_RESILIENCE4J`.

**Verify:** health check (§1) passes, and `GET /api/items` lists items.

**Drill**
```bash
docker compose restart postgres & sleep 1; curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8081/api/items; wait
```

### 3.5 Supplier feed `500`: header without `unitPrice`

**What you see**
- `POST /api/supplier-feed` answers `500`. inventory-service logs:
  ```
  ERROR ... o.a.c.c.C.[.[.[/].[dispatcherServlet] : ... Servlet.service() for servlet [dispatcherServlet] ... threw exception [Request processing failed: java.lang.ArrayIndexOutOfBoundsException: Index -1 out of bounds for length 3]
  ```
  with the trace through `SupplierFeedImporter.importFeed`.

**Impact:** the whole feed is rejected (one transaction): none of the delivery reaches the shelf.
Other functions are not affected.

**Cause:** the feed's header row names a column differently, e.g. `price` instead of `unitPrice`.
`SupplierFeedImporter.importFeed` looks each column up by its header name and does not check that it
was found, so a missing column is read at index -1.

**Mitigate**
11. Ask the supplier's account manager to resend with the header `name;quantity;unitPrice`, or with no header (that is the default column order).

**Fix (code, inventory-service):** in `SupplierFeedImporter.importFeed`, reject a header that lacks
`name`, `quantity` or `unitPrice` with a `400` that names the missing column.

**Verify:** the resent feed answers `200` with `"rejected":[]`.

**Drill**
```bash
printf 'name;quantity;price\nWireless Mouse;20;27.50\n' | curl -s -X POST \
  "http://localhost:8081/api/supplier-feed?supplier=acme-wholesale" -H "Content-Type: text/plain" --data-binary @-; echo
```

### 3.6 Packing slip held: no bin location

**What you see**
- order-service console, after a checkout is confirmed:
  `ERROR slip 5: no bin location for Desk Lamp, slip held`.
- **Reprint slip** returns `"printed": false` for that checkout.

**Impact:** the checkout is confirmed and charged, but the dock gets no slip, so the parcel does not
ship. Other checkouts are not affected.

**Cause:** the item has no warehouse bin. `PackingSlipPrinter.print` holds a slip rather than print
it without a bin. Items created by a supplier feed (`SupplierFeedImporter.importFeed`) are created
without a bin, and so are items added from the dashboard's Add form.

**Mitigate**
12. Confirm: `curl -s http://localhost:8081/api/items/{id}` shows `"bin":null`.
13. Get the bin from the warehouse lead. Bins cannot be set through the API, so with the inventory-service owner's approval run in `psql`: `update item set bin = 'D-01' where id = {id};`
14. Reprint: `curl -s -X POST http://localhost:8082/api/checkout/{checkout}/slip` and check `"printed":true`.

**Fix (code, inventory-service):** give items created by a supplier feed a bin, or put them on a
"needs bin" list before they can be sold.

**Drill**
```bash
printf 'name;quantity;unitPrice\nDesk Lamp;12;18.90\n' | curl -s -X POST \
  "http://localhost:8081/api/supplier-feed?supplier=acme-wholesale" -H "Content-Type: text/plain" --data-binary @-; echo
# note the new item's id (11 on a fresh system), then check it out
curl -s -X POST http://localhost:8082/api/checkout -H "Content-Type: application/json" \
  -d '{"customer":"acme-corp","lines":[{"itemId":11,"quantity":2}]}'; echo
docker compose logs --since 1m order-service | grep "slip"
```

### 3.7 Packing slip look-up failed: item deleted

**What you see**
- order-service console: `ERROR lookup failed for item 11` when a slip is printed or reprinted.
- inventory-service at the same moment:
  ```
  ERROR ... c.e.inventory.InventoryApplication : ... handleInventoryNotFound - Returning 404: Inventory Not Found Exception: no inventory item with id 11
  ```
- Observability platform: one incident on each service ("Failure" on order-service, "Not found" on
  inventory-service). They are one event.

**Impact:** the slip for that checkout cannot be printed. Nothing else is affected.

**Cause:** the item was deleted (`DELETE /api/items/{id}`) while confirmed orders still reference it.
`PackingSlipPrinter.print` looks each item up in inventory-service, gets `404`, and holds the slip.
If the same message appears for many items at once, inventory-service is unreachable instead (§3.3).

**Mitigate**
15. Confirm the item is gone: `curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8081/api/items/{id}` gives `404`.
16. Give the warehouse lead the order lines so the parcel is picked by hand: `select product_name, quantity from product_order where checkout_id = {checkout};` in `psql`.
17. If the item was deleted by mistake, add it again. It gets a new id, so the old orders still cannot be reprinted; record that in the ticket.

**Drill:** after the drill in §3.6, delete the item and reprint:
```bash
curl -s -X DELETE http://localhost:8081/api/items/11
curl -s -X POST http://localhost:8082/api/checkout/{checkout}/slip; echo      # "printed":false
```

### 3.8 Checkout `500`: request body is not valid JSON

**What you see**
```
ERROR ... c.e.order.checkout.CheckoutController : ... failed - POST /api/checkout failed
org.springframework.http.converter.HttpMessageNotReadableException: JSON parse error: Unexpected character (',' (code 44)): expected a value
```
The caller gets `500` "The request could not be completed".

**Impact:** only the caller that sent the bad body. The dashboard always sends valid JSON, so this
comes from an API client or a script.

**Cause:** the body could not be read into a `CheckoutRequest`. `CheckoutController.failed` treats
every unexpected error as a server error, so a client mistake is answered with `500` and logged as
an ERROR.

**Mitigate**
18. Find the caller from the access time, and send them the request format ([API_CONTRACTS.md, ORD-05](API_CONTRACTS.md#ord-05-check-out-a-basket)).

**Fix (code, order-service):** map `HttpMessageNotReadableException` to `400` in `CheckoutController`.

**Drill**
```bash
curl -s -X POST http://localhost:8082/api/checkout -H "Content-Type: application/json" \
  -d '{"customer":"acme-corp","lines":[{"itemId":,"quantity":1}]}'; echo
```

### 3.9 Checkout `500`: unknown coupon code

**What you see**
- Checkouts with a coupon fail with `500`. Checkouts without one work.
- order-service:
  ```
  WARN  ... c.e.order.checkout.CheckoutWorkflow : Checkout 21 failed at price: java.lang.NullPointerException: ...
  ERROR ... c.e.order.checkout.CheckoutController : ... failed - POST /api/checkout failed
  java.lang.NullPointerException: ...
      at com.example.order.checkout.PricingEngine.couponDiscount(PricingEngine.java:...)
  ```
- `order-audit`: `checkout 21 cancelled for customer acme-corp: internal error`.

**Impact:** every checkout that carries a code other than `WELCOME10`, `LOYAL15` or `FREESHIP`
fails. The stock it reserved is released.

**Cause:** `PricingEngine.couponDiscount` reads the percentage for the code from `PERCENT_OFF`. For
a code that is in neither `PERCENT_OFF` nor `AMOUNT_OFF` the lookup returns null, and unboxing it
throws. The customer should get "coupon not accepted", not a server error.

**Mitigate**
19. Tell support to ask the customer to check out without the coupon or with a valid one.

**Fix (code, order-service):** in `PricingEngine.couponDiscount`, reject an unknown code with
`InvalidCheckoutException` (`400`), or treat it as no discount.

**Drill**
```bash
curl -s -X POST http://localhost:8082/api/checkout -H "Content-Type: application/json" \
  -d '{"customer":"acme-corp","couponCode":"SUMMER25","lines":[{"itemId":1,"quantity":1}]}'; echo
```

### 3.10 Checkout `500`: basket of 15 units or more

**What you see**
- Checkouts with 15 or more units in total fail with `500`. Smaller baskets work.
- order-service: `Checkout 22 failed at price: java.lang.ArrayIndexOutOfBoundsException: Index 3 out of bounds for length 3`,
  then `POST /api/checkout failed` with the trace through `PricingEngine.volumeRate`.
- `order-audit`: `checkout 22 cancelled for customer acme-corp: internal error`.

**Impact:** every large basket fails, which hits the biggest orders. The stock reserved is released.

**Cause:** `PricingEngine.volumeRate` picks the discount tier as
`Math.min(units / TIER_SIZE, VOLUME_TIERS.size())`. The list has 3 tiers (indexes 0–2), so 15 units
ask for index 3.

**Mitigate**
20. Ask the customer to split the order into baskets of at most 14 units.

**Fix (code, order-service):** cap the tier index at `VOLUME_TIERS.size() - 1`.

**Drill**
```bash
curl -s -X POST http://localhost:8082/api/checkout -H "Content-Type: application/json" \
  -d '{"customer":"acme-corp","lines":[{"itemId":5,"quantity":10},{"itemId":7,"quantity":6}]}'; echo
```

### 3.11 Customer summary `500`

**What you see**
```
ERROR ... c.e.order.checkout.CheckoutController : ... failed - GET /api/checkout/summary failed
java.lang.ArithmeticException: / by zero
    at com.example.order.checkout.CustomerSummary.of(CustomerSummary.java:...)
```
The dashboard's **Show summary** shows an error for that customer.

**Impact:** only the summary, and only for customers with no confirmed checkout (new customers, or
those whose checkouts all failed). Checkout is not affected.

**Cause:** `CustomerSummary.of` divides by the number of confirmed checkouts to work out the
averages, without checking for zero.

**Mitigate:** none needed. Support can read the customer's checkouts from `GET /api/checkout`.

**Fix (code, order-service):** return zero averages when there is no confirmed checkout.

**Drill**
```bash
curl -s "http://localhost:8082/api/checkout/summary?customer=initech"; echo
```

### 3.12 inventory-service hangs: order-service and shipping-service stop answering

**What you see**
- inventory-service is running (or `(Paused)` in `docker compose ps`) but `/api/items` gets no
  answer. It logs nothing.
- Checkouts and shipments get no answer: the dashboard gives up after 10 s (`no answer within 10 s`),
  callers with a timeout time out. Within 30-60 s under customer traffic, order-service and
  shipping-service stop answering **everything**, `/actuator/health` included: the Order Service and
  Shipping Service badges on the dashboard read `service not answering`.
- order-service and shipping-service log no error of their own. Every 10 s Tomcat's stuck-thread
  detector reports each request thread waiting for inventory-service, with the thread's stack trace
  (in `InventoryClient`, reading the answer):
  ```
  WARN ... o.a.c.valves.StuckThreadDetectionValve : ... log - Thread [http-nio-8082-exec-1] (id=[33]) has been active for [14,255] milliseconds (since [...]) to serve the same request for [http://order-service:8082/api/checkout] and may be stuck (configured threshold for this StuckThreadDetectionValve is [10] seconds). There is/are [16] thread(s) in total that are monitored by this Valve and may be stuck.
  ```
  and the same in shipping-service for `/api/shipments`. 16 stuck threads is all of them.
- **Take payment** answers `503`: "Payment failed: order-service did not answer within 3 s. Please
  try again shortly." payment-service logs, with the stack trace (`SocketTimeoutException: Read timed out`):
  ```
  ERROR ... com.example.payment.PaymentService : ... capture - Payment for checkout 117 failed: order-service did not answer within 3 s about checkout 117
  ```
- Customer traffic card: checkouts, payments and shipments all failing (`no answer within 5 s`,
  `HTTP 503: Payment failed: order-service did not answer within 3 s ...`).

**Impact:** no checkouts, no payments, no shipments, and none of order-service's or
shipping-service's other endpoints (lists, summary, reprint, settings) while their threads are used
up. Checkouts that were waiting finish when inventory-service answers again; their callers have
given up by then, so customers may retry and see `Checkout N is already paid` / `already shipped`.

**Cause:** infrastructure: inventory-service accepts connections but does not answer (hung JVM,
paused container, long GC pause). Made worse by configuration: with Resilience4j off (the default),
order-service and shipping-service call inventory-service with **no read timeout**, so each call holds
one of their 16 request threads until it answers. payment-service fails only because order-service
does not answer it.

**Mitigate**
21. `docker compose ps inventory-service`. `(Paused)`: `docker compose unpause inventory-service`. Running but not answering: `docker compose restart inventory-service`.
22. To keep the shop working while inventory-service is unavailable, switch order-service and shipping-service to Resilience4j (or tick the two checkboxes on the dashboard). Threads already stuck stay stuck until inventory-service answers or the service restarts:
    `curl -s -X PUT http://localhost:8082/api/checkout/settings -H "Content-Type: application/json" -d '{"resilience4j":true}'; echo`
    `curl -s -X PUT http://localhost:8084/api/shipments/settings -H "Content-Type: application/json" -d '{"resilience4j":true}'; echo`
23. If order-service or shipping-service does not answer the settings call (all threads stuck), restart it: `docker compose restart order-service shipping-service`. The setting comes back from `INVENTORY_RESILIENCE4J`; set it again after the restart.
24. With Resilience4j on, checkouts are accepted as `PENDING` (`202`) and shipments `QUEUED` (`202`); payments work. Watch the circuit breaker: `curl -s http://localhost:8082/api/checkout/settings` shows `OPEN` while inventory-service is unavailable, then `HALF_OPEN` and `CLOSED` once it answers. The `PENDING` checkouts and `QUEUED` shipments are finished within about 30 s after that, with no action.

**Verify:** `/api/items` answers. order-service and shipping-service health answer `UP` in under a
second. No new `may be stuck` lines; the Customer traffic card shows no failures. With Resilience4j
on: both breakers `CLOSED`, no `PENDING` checkout with `waiting for inventory-service` left.

**Drill:** scenario 9 in [LOG_SCENARIOS.md](../LOG_SCENARIOS.md#9-inventory-service-goes-down-three-cases),
case B (Resilience4j off: the services stop answering) and case C (Resilience4j on: checkouts
`PENDING`, shipments `QUEUED`, payments work). Needs the customer traffic running. In short:
```bash
docker compose pause inventory-service
sleep 60
curl -s -m 5 -o /dev/null -w "order health %{http_code}\n" http://localhost:8082/actuator/health   # 000: no answer
docker compose unpause inventory-service
```

## 4. Follow-up: stock left reserved

After §3.1, §3.3, §3.12 or an order-service restart, units may stay reserved for checkouts that never
finished. order-service logs `Checkout {id}: could not return {n} x '{item}' to stock, release them
by hand: ...` when a release fails, and a checkout cut off by a restart stays `PENDING`. A `PENDING`
checkout with a `pending_reason` (`waiting for inventory-service`) is a Resilience4j fallback: it holds
no stock yet, and order-service finishes it on its own once inventory-service answers. Leave it alone.

List what is still held (read-only, in `psql`):

```sql
select c.id as checkout, c.status, c.customer, m.item_id, -sum(m.delta) as units_held
from checkouts c
join stock_movement m
  on m.reason in ('reserved for checkout ' || c.id, 'released from checkout ' || c.id)
where c.status <> 'CONFIRMED'
  and c.created_at < now() - interval '5 minutes'
group by c.id, c.status, c.customer, m.item_id
having sum(m.delta) < 0
order by c.id, m.item_id;
```

25. With inventory-service up, return each row's units once: `curl -s -X POST "http://localhost:8081/api/stock/{item_id}/release?units={units_held}&checkout={checkout}"`. Releases are not idempotent, so never send one twice.
26. Run the query again. It must return no rows.
27. For checkouts still `PENDING` without a `pending_reason`, and only with the order-service owner's approval: `update checkouts set status = 'FAILED', failure_reason = 'stock released manually' where id = {checkout} and status = 'PENDING';`

## 5. Warnings that need no incident response

| You see | Meaning | Action |
|---|---|---|
| Checkout `409`; inventory-service WARN `Checkout {id} asked for {n} x '{item}' but only {m} are in stock` | Not enough stock: a normal business outcome | None. Restock through a supplier feed if it keeps happening for one item. |
| `order-audit` WARN `checkout {id} invoice check failed: charged {x} USD, invoice says {y} USD` | The amount charged and Finance's invoice total differ | Ticket to Finance with the checkout id and both amounts. Do not refund. |
| `feed {supplier} row {n} rejected: {row}` on the inventory-service console | A feed row could not be read (wrong cell count, blank name, decimal comma, negative value) | Ask the supplier for corrected rows **only for the rejected lines**. Applied rows are already in stock. |
| `low stock: {item} has {n} left (reorder at 5)` | Buyers' reorder list | None |

## 6. Escalation

| Area | Contact | For |
|---|---|---|
| inventory-service | Inventory service owner, _fill in_ | §3.1, §3.2, §3.5, §3.6, §3.7 |
| order-service | Order service owner, _fill in_ | §3.8–§3.11, §4 |
| Platform (Docker host, Postgres, PgBouncer) | Platform on-call, _fill in_ | §3.3, §3.4, §3.12 |
| Warehouse | Warehouse lead, _fill in_ | §3.6, §3.7 |
| Finance | Finance, _fill in_ | Invoice check warnings (§5) |
