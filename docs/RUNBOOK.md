# Runbook: Shop service incidents (inventory-service, order-service)

This runbook is for on-call engineers handling incidents in the shop system: how to recognise each incident seen in inventory-service, order-service and their database, what it affects, what causes it, and how to recover. Each ends with a drill to reproduce it in a test environment.

| | |
|---|---|
| **Services** | `inventory-service` (8081), `order-service` (8082), `pgbouncer` (6432, internal), `postgres` (5432, internal) |
| **Applies to** | Branch `main`, deployed with `docker compose` |
| **Last reviewed** | 2026-12-01 |
| **Related** | [Architecture overview](ARCHITECTURE.md) · [API contracts and service dependencies](API_CONTRACTS.md) · [Log scenarios](../LOG_SCENARIOS.md) |

Run the commands from the repository root (where `docker-compose.yml` is). Replace `localhost` with
the server's host name when you are not on it. **Drills are for test environments only.** They
create real checkouts, change stock, or take the system down.

---

## 1. Before you start

| Component | Compose service | Port | Depends on |
|---|---|---|---|
| Dashboard and inventory API | `inventory-service` | 8081 | pgbouncer |
| Orders and checkout API | `order-service` | 8082 | pgbouncer, inventory-service |
| Connection pooler | `pgbouncer` | 6432 (internal) | postgres |
| Database `shop` | `postgres` | 5432 (internal) | n/a |

**Things to know**

- There is **one database connection for the whole system**. PgBouncer lends it to one transaction
  at a time. Anything that holds it stops both services, and a request that waits more than 5 s for
  it is refused.
- Checkout calls inventory-service for every basket line. The dashboard page is served by
  inventory-service.
- **Never run `docker compose down`** on a live system. Postgres has no volume, and `down` deletes
  all data.

**Health check**

```bash
docker compose ps                                     # all four up, postgres "healthy"
curl -s -o /dev/null -w "inventory %{http_code} in %{time_total}s\n" http://localhost:8081/api/items
curl -s -o /dev/null -w "orders    %{http_code} in %{time_total}s\n" http://localhost:8082/api/orders
curl -s http://localhost:8082/actuator/health; echo   # {"status":"UP"}
curl -s http://localhost:8081/api/reconciliation; echo
docker compose logs --since 15m order-service inventory-service | grep -E " ERROR |^ERROR"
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
| 3.3 | inventory-service unavailable: checkout `503` | order-service | Infrastructure | High | `service:inventory-service` |
| 3.4 | Postgres starting up | postgres, both services | Infrastructure | High (transient) | `service:postgres` |
| 3.5 | Supplier feed `500`: header without `unitPrice` | inventory-service | Application | Medium | `SupplierFeedImporter.importFeed` |
| 3.6 | Packing slip held: no bin location | order-service | Application / data | Medium | Items created without a bin (`SupplierFeedImporter.importFeed`) |
| 3.7 | Packing slip look-up failed: item deleted | order-service, inventory-service | Data | Low | Item deleted while orders still reference it |
| 3.8 | Checkout `500`: request body is not valid JSON | order-service | Client / application | Low | `CheckoutRequest`, `CheckoutController.failed` |
| 3.9 | Checkout `500`: unknown coupon code | order-service | Application | High | `PricingEngine.couponDiscount` |
| 3.10 | Checkout `500`: basket of 15 units or more | order-service | Application | High | `PricingEngine.volumeRate` |
| 3.11 | Customer summary `500` | order-service | Application | Low | `CustomerSummary.of` |

Stock left reserved after a failed checkout is handled in §4. Warnings that need no incident
response are in §5.

## 3. Incidents

### 3.1 Database connection exhausted during stock reconciliation

**What you see**
- Requests to **both** services take about 5 s and then fail. order-service `/actuator/health` is `DOWN`.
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

**Impact:** every database call of both services fails: inventory list, reservations, supplier
feeds, order list, checkout, customer summary. It lasts until the run is cancelled.
See [API_CONTRACTS.md §9.3](API_CONTRACTS.md#93-database-path-unavailable-or-saturated).

**Cause:** `StockReconciliation.coordinate` runs `StockReconciliation.checkAll` inside one read-only
transaction, which holds PgBouncer's only server connection for the whole run. `checkAll` hands each
item's ledger query (`StockMovementRepository.ledgerStock`) to 4 worker threads. Each worker needs a
connection of its own, so it waits 5 s, is refused, and the item is retried in the next pass, with no
limit on passes. The run never finishes, and every other request in both services queues behind it.

**Confirm:** `curl -s http://localhost:8081/api/reconciliation` shows `"state":"running"` with
`retrying` equal to `items`. In `psql`, PgBouncer's session is `idle in transaction` with an old
`xact_start`:
`select pid, state, now() - xact_start as xact_age from pg_stat_activity where datname = 'shop' and backend_type = 'client backend';`

**Mitigate**
1. Cancel the run: `curl -s -X POST http://localhost:8081/api/reconciliation/cancel`
2. Expect a burst of `inventory-pool - Interrupted during connection acquisition` errors as the workers stop (§3.2).
3. Check that both services answer again within a second (health check, §1).
4. Do not start another reconciliation until the fix is deployed.

**Fix (code, inventory-service):** in `StockReconciliation.checkAll`, run the ledger checks without
holding the snapshot transaction while the workers wait, and stop after a fixed number of passes.

**Verify:** both APIs answer `200` in under a second. No new `query_wait_timeout` in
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
- Checkout answers `503`: "Inventory is not reachable right now, please try again shortly".
- order-service, three times per call:
  ```
  WARN  ... c.e.order.checkout.InventoryClient : Inventory reserve of item 1 did not go through (attempt 1/3): I/O error on POST request for "http://inventory-service:8081/api/stock/1/reserve": inventory-service
  ERROR ... c.e.order.checkout.CheckoutWorkflow : Checkout 7 failed at reserve-stock: Retries exhausted after 3 attempts calling inventory-service to reserve item 1
  ```
  with `InventoryUnavailableException` caused by `UnknownHostException` (container stopped),
  `Connection refused` or `Read timed out`.
- `order-audit`: `checkout 7 cancelled for customer acme-corp: inventory unavailable`.
- The dashboard at `:8081` does not load. On a page that is already open, the order cards still work.

**Impact:** no checkouts and no packing slips. No inventory, supplier feed or reconciliation actions.
Order lists, direct orders and checkout history still work
([API_CONTRACTS.md §9.1](API_CONTRACTS.md#91-inventory-service-unavailable)).

**Cause:** infrastructure. inventory-service is stopped, crashed or restarting, or its name does not
resolve on the compose network. `InventoryClient.call` is only where it surfaces. The code is not at
fault.

**Mitigate**
5. `docker compose ps inventory-service`. If it exited, read `docker compose logs --tail 200 inventory-service` (look for `OutOfMemoryError`, `Killed`, `APPLICATION FAILED TO START`).
6. Start it: `docker compose start inventory-service` (or `docker compose up -d inventory-service`).
7. If it runs but cannot be reached: `docker compose exec order-service getent hosts inventory-service` must print an address.
8. Once it is back, check for stock left reserved by checkouts that failed part-way (§4).

**Verify:** `/api/items` answers `200`. A checkout returns `201`. No new `did not go through` lines.

**Drill**
```bash
docker compose stop inventory-service
curl -s -X POST http://localhost:8082/api/checkout -H "Content-Type: application/json" \
  -d '{"customer":"acme-corp","lines":[{"itemId":1,"quantity":1}]}'; echo      # 503 after ~1.5 s
docker compose start inventory-service
```

### 3.4 Postgres starting up

**What you see**
- postgres: `FATAL:  the database system is starting up`.
- Requests to both services fail for the few seconds Postgres takes to start. The services' errors
  look like §3.1 (`An I/O error occurred while sending to the backend`, `This connection has been closed`).
- Observability platform: an incident on `postgres` ("Unavailable").

**Impact:** both services fail every database call until Postgres accepts connections. Usually a
few seconds.

**Cause:** infrastructure. Postgres was restarted (host reboot, `docker compose restart postgres`,
a fresh `up`) while the services were taking traffic.

**Mitigate**
9. Wait for `docker compose ps postgres` to show `healthy`. The services reconnect on their own.
10. If Postgres came back **empty** (its container was recreated), restart both services so they recreate their tables and seed data: `docker compose restart inventory-service order-service`.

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

## 4. Follow-up: stock left reserved

After §3.1, §3.3 or an order-service restart, units may stay reserved for checkouts that never
finished. order-service logs `Checkout {id}: could not return {n} x '{item}' to stock, release them
by hand: ...` when a release fails, and a checkout cut off by a restart stays `PENDING`.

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

21. With inventory-service up, return each row's units once: `curl -s -X POST "http://localhost:8081/api/stock/{item_id}/release?units={units_held}&checkout={checkout}"`. Releases are not idempotent, so never send one twice.
22. Run the query again. It must return no rows.
23. For checkouts still `PENDING`, and only with the order-service owner's approval: `update checkouts set status = 'FAILED', failure_reason = 'stock released manually' where id = {checkout} and status = 'PENDING';`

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
| Platform (Docker host, Postgres, PgBouncer) | Platform on-call, _fill in_ | §3.3, §3.4 |
| Warehouse | Warehouse lead, _fill in_ | §3.6, §3.7 |
| Finance | Finance, _fill in_ | Invoice check warnings (§5) |
