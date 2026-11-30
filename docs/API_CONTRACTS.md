# API Contracts and Service Dependencies

| | |
|---|---|
| **System** | Java Microservices App (shop) |
| **Applies to** | `inventory-service` 0.0.1-SNAPSHOT, `order-service` 0.0.1-SNAPSHOT, branch `main` |
| **Status** | Current |
| **Last reviewed** | 2026-12-01 |
| **Related** | [Architecture overview](ARCHITECTURE.md) · [Incident runbook](RUNBOOK.md) · [README](../README.md) |

### Revision history

| Version | Date | Change |
|---|---|---|
| 1.0 | 2026-12-01 | First version, written from the code on `main` |

---

## 1. Purpose and scope

This document is the reference for every interface the two services expose and use:

- the request and response contract of each endpoint;
- who calls each endpoint (the dashboard, the other service, or nobody in this repository);
- what each endpoint calls in turn: other services, database tables, and external systems;
- how data moves between the services;
- what is affected when each dependency fails.

Use it to judge the impact of changing an endpoint, and to understand the blast radius of an outage.
Base URLs: `inventory-service` `http://<host>:8081`, `order-service` `http://<host>:8082`. Inside the
compose network, `order-service` calls `http://inventory-service:8081`.

All APIs are JSON over HTTP, without versioning or authentication. Each controller allows any
origin (CORS `*`).

## 2. Interface inventory

| ID | Service | Method | Path | Purpose | Consumers |
|---|---|---|---|---|---|
| INV-01 | inventory | GET | `/api/items` | List all items | Dashboard (Inventory Service card) |
| INV-02 | inventory | GET | `/api/items/{id}` | Get one item | **order-service** (`PackingSlipPrinter` via `InventoryClient.getItem`) |
| INV-03 | inventory | POST | `/api/items` | Add an item | Dashboard (Inventory Service card, Add) |
| INV-04 | inventory | PUT | `/api/items/{id}` | Correct an item's name, quantity or price | None in this repository (back-office API) |
| INV-05 | inventory | DELETE | `/api/items/{id}` | Remove an item | Dashboard (Inventory Service card, Delete) |
| INV-06 | inventory | POST | `/api/stock/{id}/reserve` | Reserve stock for a checkout | **order-service** (`CheckoutWorkflow.run` via `InventoryClient.reserve`) |
| INV-07 | inventory | POST | `/api/stock/{id}/release` | Return reserved stock | **order-service** (`CheckoutWorkflow.fail` via `InventoryClient.release`) |
| INV-08 | inventory | POST | `/api/supplier-feed` | Apply a supplier restock feed | Dashboard (Supplier restock feed card) |
| INV-09 | inventory | GET | `/api/reconciliation` | Reconciliation status | Dashboard (polled every 2 s) |
| INV-10 | inventory | POST | `/api/reconciliation/start` | Start a reconciliation run | Dashboard (Run reconciliation) |
| INV-11 | inventory | POST | `/api/reconciliation/cancel` | Cancel the running reconciliation | Dashboard (Cancel reconciliation) |
| INV-12 | inventory | GET | `/` | Operations dashboard page | Browser |
| ORD-01 | order | GET | `/api/orders` | List all order lines | Dashboard (Order Service card) |
| ORD-02 | order | GET | `/api/orders/{id}` | Get one order line | None in this repository |
| ORD-03 | order | POST | `/api/orders` | Place a direct order | Dashboard (Order Service card, Order) |
| ORD-04 | order | DELETE | `/api/orders/{id}` | Cancel a direct order | Dashboard (Order Service card, Cancel) |
| ORD-05 | order | POST | `/api/checkout` | Check out a basket | Dashboard (Checkout card, Place order) |
| ORD-06 | order | GET | `/api/checkout` | 20 most recent checkouts | Dashboard (Checkout card, Recent checkouts; refreshed after each checkout) |
| ORD-07 | order | GET | `/api/checkout/{id}` | Get one checkout | None in this repository |
| ORD-08 | order | GET | `/api/checkout/summary` | A customer's checkout summary | Dashboard (Checkout card, Show summary) |
| ORD-09 | order | POST | `/api/checkout/{id}/slip` | Reprint a packing slip | Dashboard (Recent checkouts, Reprint slip) |
| ORD-10 | order | GET | `/actuator/health` | Health | Monitoring (none configured in this repository) |
| ORD-11 | order | GET | `/actuator/unified-metrics` | JVM and container metrics | Monitoring (none configured in this repository) |

## 3. Service dependency map

### 3.1 Diagram

```mermaid
flowchart LR
    ui([Dashboard<br/>browser])

    subgraph ORD[order-service :8082]
        o5["ORD-05 POST /api/checkout"]
        o9["ORD-09 POST /api/checkout/:id/slip"]
        oRest["ORD-01..04, ORD-06..08<br/>orders and checkout reads"]
        o10["ORD-10 /actuator/health"]
        o11["ORD-11 /actuator/unified-metrics"]
    end

    subgraph INV[inventory-service :8081]
        i6["INV-06 POST /api/stock/:id/reserve"]
        i7["INV-07 POST /api/stock/:id/release"]
        i2["INV-02 GET /api/items/:id"]
        iRest["INV-01, INV-03..05, INV-08, INV-10<br/>items, supplier feed, reconciliation"]
        iMem["INV-09, INV-11<br/>reconciliation status / cancel"]
    end

    db[("PgBouncer :6432<br/>→ Postgres 'shop'<br/>(1 server connection)")]
    dk[["Docker Engine API"]]

    ui --> o5 & o9 & oRest
    ui --> iRest & iMem
    o5 -- "each basket line" --> i6
    o5 -- "on failure, each reserved line" --> i7
    o5 -- "each order line (packing slip)" --> i2
    o9 -- "each order line" --> i2
    o5 & o9 & oRest & o10 --> db
    i6 & i7 & i2 & iRest --> db
    o11 --> dk
```

### 3.2 Dependency register

Each row is one dependency between components.

| # | Consumer | Provider | Interface | Called from | When | Mode | Criticality to the consumer |
|---|---|---|---|---|---|---|---|
| D1 | Dashboard | inventory-service | INV-01, 03, 05, 08–12 | `static/index.html` | User actions; INV-09 every 2 s | Sync HTTP from browser | Inventory, feed and reconciliation cards |
| D2 | Dashboard | order-service | ORD-01, 03–06, 08, 09 | `static/index.html` | User actions | Sync HTTP from browser (cross-origin, port 8082) | Orders, checkout, summary and reprint cards |
| D3 | order-service | inventory-service | INV-06 reserve | `CheckoutWorkflow.run` → `InventoryClient.reserve` | Each basket line, in order, before pricing | Sync HTTP, retried | **Critical**: no checkout without it |
| D4 | order-service | inventory-service | INV-07 release | `CheckoutWorkflow.fail` → `InventoryClient.release` | Each line already reserved, when a checkout fails | Sync HTTP, retried | Compensation: when it fails, units stay reserved until released by hand |
| D5 | order-service | inventory-service | INV-02 item | `PackingSlipPrinter.print` → `InventoryClient.getItem` | Each order line, after a checkout is confirmed (ORD-05) and on reprint (ORD-09) | Sync HTTP, retried | Degrading: the slip is held; the checkout result is unchanged |
| D6 | inventory-service | PgBouncer → Postgres | JDBC (`inventory-pool`) | Repositories | Every database call | Sync | **Critical** for INV-01..08 and the INV-10 run |
| D7 | order-service | PgBouncer → Postgres | JDBC (`order-pool`) | Repositories | Every database call | Sync | **Critical** for ORD-01..09; ORD-10 reports it |
| D8 | PgBouncer | Postgres | One server connection | n/a | Lent to one transaction at a time | Sync | **Critical**: the only path to the database |
| D9 | order-service | Docker Engine | `/var/run/docker.sock`, container stats | `UnifiedMetricsEndpoint.getUnifiedMetrics` | Each ORD-11 call | Sync | ORD-11 only |

`inventory-service` calls no other service. The only service-to-service calls in the system go
from `order-service` to `inventory-service` (D3–D5).

### 3.3 Endpoint dependency matrix

What each endpoint uses downstream. R = read, W = write.

| Endpoint | Handler | Calls inventory-service | Tables | Other outputs |
|---|---|---|---|---|
| INV-01 | `InventoryApplication.getAll` | n/a | `item` R | n/a |
| INV-02 | `InventoryApplication.getOne` | n/a | `item` R | n/a |
| INV-03 | `InventoryApplication.create` | n/a | `item` W, `stock_movement` W | n/a |
| INV-04 | `InventoryApplication.update` | n/a | `item` R/W | n/a |
| INV-05 | `InventoryApplication.delete` | n/a | `item` W | n/a |
| INV-06 | `StockController.reserve` → `StockService.reserve` | n/a | `item` R/W, `stock_movement` W | Console: low stock |
| INV-07 | `StockController.release` → `StockService.release` | n/a | `item` R/W, `stock_movement` W | n/a |
| INV-08 | `SupplierFeedController.upload` → `SupplierFeedImporter.importFeed` | n/a | `item` R/W, `stock_movement` W | Console: reject report, low stock |
| INV-09 | `ReconciliationController.status` → `StockReconciliation.status` | n/a | none (in memory) | n/a |
| INV-10 | `ReconciliationController.start` → `StockReconciliation.start` | n/a | `item` R, `stock_movement` R (in the background run) | Console: reconciliation progress |
| INV-11 | `ReconciliationController.cancel` → `StockReconciliation.cancel` | n/a | none | n/a |
| INV-12 | static `index.html` | n/a | none | n/a |
| ORD-01 | `OrderApplication.getAll` | n/a | `product_order` R | n/a |
| ORD-02 | `OrderApplication.getOne` | n/a | `product_order` R | n/a |
| ORD-03 | `OrderApplication.create` | n/a | `product_order` W | `order-trace` |
| ORD-04 | `OrderApplication.delete` | n/a | `product_order` R/W | `order-trace` |
| ORD-05 | `CheckoutController.checkout` → `CheckoutWorkflow.run` | INV-06 per line; INV-02 per line (slip); INV-07 per reserved line on failure | `checkouts` W, `product_order` W | `order-trace`, `order-audit`, console: packing slip |
| ORD-06 | `CheckoutController.recent` → `CheckoutWorkflow.recent` | n/a | `checkouts` R | n/a |
| ORD-07 | `CheckoutController.one` | n/a | `checkouts` R | n/a |
| ORD-08 | `CheckoutController.summary` → `CustomerSummary.of` | n/a | `checkouts` R | n/a |
| ORD-09 | `CheckoutController.reprintSlip` → `CheckoutWorkflow.reprintSlip` → `PackingSlipPrinter.print` | INV-02 per line | `checkouts` R, `product_order` R | Console: packing slip |
| ORD-10 | Spring Boot actuator | n/a | Database health check | n/a |
| ORD-11 | `UnifiedMetricsEndpoint.getUnifiedMetrics` | n/a | none | Docker Engine API |

### 3.4 Console outputs read by people

Some outputs are read by people rather than by programs. A change to their wording affects those
readers.

| Output | Written by | Read by |
|---|---|---|
| Packing slips (`slip {checkout} ...`) | `PackingSlipPrinter.print` (order-service) | Warehouse dock label printer |
| Low stock (`low stock: {item} has {n} left (reorder at 5)`) | `StockService` and `SupplierFeedImporter` (inventory-service) | Buyers (reorder list) |
| Reject report (`feed {supplier} row {n} rejected: ...`) | `SupplierFeedImporter.importFeed` (inventory-service) | Supplier account managers |
| Reconciliation progress (`reconcile run {n} ...`) | `StockReconciliation` (inventory-service) | Stock team |
| `order-audit` | `CheckoutAudit` (order-service) | Finance |

## 4. Call chains by business flow

### 4.1 Checkout: ORD-05

```
Dashboard ── POST /api/checkout ──► order-service CheckoutController.checkout
  └─ CheckoutWorkflow.run
       ├─ validate request                                  (no writes when it fails)
       ├─ CheckoutRepository.save                           checkouts: insert PENDING
       ├─ for each basket line:   [step reserve-stock]
       │    InventoryClient.reserve ── POST /api/stock/{id}/reserve ──► inventory-service
       │         StockController.reserve → StockService.reserve
       │              item: quantity -= units; stock_movement: insert (-units)
       ├─ PricingEngine.quote                               [step price]
       ├─ for each line: OrderRepository.save               [step record-orders]  product_order: insert
       ├─ Checkout.confirm; CheckoutRepository.save         [step confirm]  checkouts: CONFIRMED
       ├─ CheckoutAudit.confirmed                           order-audit
       ├─ InvoiceCheck.invoiceTotal / matches               order-audit WARN when they differ
       └─ PackingSlipPrinter.print
            └─ for each order line:
                 InventoryClient.getItem ── GET /api/items/{id} ──► inventory-service
                      InventoryApplication.getOne            item: read (bin)
```

### 4.2 Checkout failure: ORD-05, compensation

```
any step throws ─► CheckoutWorkflow.fail
  ├─ for each line already reserved:
  │    InventoryClient.release ── POST /api/stock/{id}/release ──► inventory-service
  │         StockController.release → StockService.release
  │              item: quantity += units; stock_movement: insert (+units)
  │    (if the call fails: ERROR "could not return ... release them by hand", continue)
  ├─ Checkout.fail(reason); CheckoutRepository.save         checkouts: FAILED
  └─ CheckoutAudit.cancelled                                 order-audit WARN
then CheckoutController maps the exception to 400 / 409 / 503 / 500 (§8)
```

### 4.3 Packing slip reprint: ORD-09

```
Dashboard ── POST /api/checkout/{id}/slip ──► CheckoutController.reprintSlip
  └─ CheckoutWorkflow.reprintSlip
       ├─ CheckoutRepository.findById                       checkouts: read (must be CONFIRMED)
       ├─ OrderRepository.findByCheckoutIdOrderById         product_order: read
       └─ PackingSlipPrinter.print → InventoryClient.getItem ── GET /api/items/{id} ──► inventory-service (each line)
```

### 4.4 Direct order and cancel: ORD-03, ORD-04

```
Dashboard ── POST /api/orders ──► OrderApplication.create → OrderRepository.save; WorkflowTrace.order
Dashboard ── DELETE /api/orders/{id} ──► OrderApplication.delete → OrderRepository.delete; WorkflowTrace.order
(no call to inventory-service; stock is not changed)
```

### 4.5 Supplier restock feed: INV-08

```
Dashboard ── POST /api/supplier-feed?supplier= (text/plain) ──► SupplierFeedController.upload
  └─ SupplierFeedImporter.importFeed   (one transaction)
       for each row: ItemRepository.findFirstByNameIgnoreCase → item insert/update
                     stock_movement: insert (+units, "delivered by {supplier}")
       rejected rows → reject report (stdout)
```

### 4.6 Stock reconciliation: INV-10, INV-09, INV-11

```
Dashboard ── POST /api/reconciliation/start ──► ReconciliationController.start → StockReconciliation.start
  └─ thread reconcile-{run}: read-only transaction (held for the whole run)
       ItemRepository.findAll                               item: read once
       pass 1..n on 4 workers: StockMovementRepository.ledgerStock(itemId)   stock_movement: read
Dashboard ── GET /api/reconciliation (every 2 s) ──► StockReconciliation.status   (in memory)
Dashboard ── POST /api/reconciliation/cancel ──► StockReconciliation.cancel        (stops workers, interrupts run)
```

### 4.7 Item maintenance: INV-01, INV-03..05

```
INV-01 GET    → InventoryApplication.getAll  → item: read
INV-03 POST   → InventoryApplication.create  → item: insert; stock_movement: insert ("opening stock")
INV-04 PUT    → InventoryApplication.update  → item: update (no ledger movement)
INV-05 DELETE → InventoryApplication.delete  → item: delete
```

### 4.8 Checkout reads: ORD-06, ORD-07, ORD-08

```
ORD-06 → CheckoutWorkflow.recent  → CheckoutRepository.findTop20ByOrderByIdDesc
ORD-07 → CheckoutRepository.findById
ORD-08 → CustomerSummary.of       → CheckoutRepository.findByCustomerIgnoreCase
```

## 5. inventory-service API

Common error body:

```json
{ "timestamp": "2026-12-01T10:15:30.123Z", "status": 404, "error": "InventoryNotFoundException",
  "message": "Inventory Not Found Exception: no inventory item with id 42" }
```

**Item** (response of INV-01..04, INV-06, INV-07):

| Field | Type | Notes |
|---|---|---|
| `id` | integer | Generated |
| `name` | string | |
| `quantity` | integer | Units on the shelf now |
| `unitPrice` | number | Price per unit |
| `bin` | string, nullable | Warehouse location, e.g. `A-03` |

```json
{ "id": 1, "name": "Laptop", "quantity": 8, "unitPrice": 1200.0, "bin": "A-01" }
```

### INV-01 List items

`GET /api/items` → `200` array of Item. Consumers: Dashboard.

### INV-02 Get item

`GET /api/items/{id}`

| | |
|---|---|
| Success | `200` Item |
| Errors | `404` `InventoryNotFoundException` |
| Consumers | order-service `InventoryClient.getItem`, from `PackingSlipPrinter.print` (ORD-05, ORD-09). Uses `id`, `name`, `bin`. |

### INV-03 Add item

`POST /api/items`, body: Item without `id` (`name`, `quantity`, `unitPrice`, optional `bin`).

| | |
|---|---|
| Success | `200` Item as saved |
| Side effects | `item` insert; `stock_movement` insert (`+quantity`, `opening stock`) |
| Consumers | Dashboard (sends `name`, `quantity`, `unitPrice`) |

### INV-04 Correct item

`PUT /api/items/{id}`, body: Item.

| | |
|---|---|
| Behaviour | `name` and `quantity` are replaced with the values sent. `unitPrice` is changed only when it is greater than 0. `bin` is not changed. No ledger movement is written. |
| Success | `200` Item |
| Errors | `404` `InventoryNotFoundException` |
| Consumers | None in this repository |

### INV-05 Remove item

`DELETE /api/items/{id}` → `200`, empty body (also when the item does not exist). The item's ledger
movements are kept. Existing order lines that reference the item are not checked.
Consumers: Dashboard.

### INV-06 Reserve stock

`POST /api/stock/{id}/reserve?units={units}&checkout={checkout}`

| | |
|---|---|
| Parameters | `id`: item id. `units`: integer > 0, required. `checkout`: checkout reference, required (order-service sends its checkout id). |
| Body | none |
| Success | `200` Item after the reservation (`quantity` is what is left) |
| Errors | `400` `BadRequest` (`units` ≤ 0) · `404` `InventoryNotFoundException` · `409` `InsufficientStock` |
| Side effects | `item.quantity -= units`; `stock_movement` insert (`-units`, `reserved for checkout {checkout}`); console low-stock notice when fewer than 5 units are left |
| Transaction | One per call, so two concurrent reservations of the last units cannot both succeed |
| Consumers | order-service `InventoryClient.reserve`, from `CheckoutWorkflow.run`. Uses `id`, `name`, `unitPrice`; relies on `404` and `409`. |

`409` body:

```json
{ "timestamp": "2026-12-01T10:15:30.123Z", "status": 409, "error": "InsufficientStock",
  "message": "Insufficient stock for item 6: requested 99, available 15",
  "itemId": 6, "requested": 99, "available": 15 }
```

### INV-07 Release stock

`POST /api/stock/{id}/release?units={units}&checkout={checkout}`

| | |
|---|---|
| Parameters | As INV-06. `units` must be the number reserved; the provider does not check it. |
| Success | `200` Item after the release |
| Errors | `404` `InventoryNotFoundException` |
| Side effects | `item.quantity += units`; `stock_movement` insert (`+units`, `released from checkout {checkout}`) |
| Consumers | order-service `InventoryClient.release`, from `CheckoutWorkflow.fail` |

### INV-08 Apply supplier feed

`POST /api/supplier-feed?supplier={supplier}`, `Content-Type: text/plain`

Body: one row per product, `;`-separated. Without a header row the columns are
`name;quantity;unitPrice`. If the first row contains a column named `name`, it is read as the header
and gives the column order.

```
name;quantity;unitPrice
Wireless Mouse;20;27.50
Desk Lamp;12;18.90
```

| | |
|---|---|
| Behaviour | Known product (by name, ignoring case): delivered units are added and the price is replaced. Unknown product: a new item is created. Rows are rejected if they have the wrong number of cells, a blank name, a non-numeric or negative quantity or price. |
| Success | `200` FeedResult |
| Errors | `415` if the body is not `text/plain`; `400` if `supplier` is missing |
| Side effects | `item` insert/update; `stock_movement` insert per applied row (`delivered by {supplier}`); reject report and low-stock notices on the console |
| Transaction | The whole feed is one transaction |
| Consumers | Dashboard |

```json
{ "supplier": "acme-wholesale", "rows": 2, "imported": 2, "created": 1, "rejected": [] }
```

### INV-09 Reconciliation status

`GET /api/reconciliation` → `200` Status. Served from memory; no database access.

```json
{ "run": 1, "state": "running", "pass": 1, "items": 10, "checked": 4, "mismatched": 0,
  "retrying": 0, "startedAt": "2026-12-01T10:15:30.123Z" }
```

`state`: `idle` (no run yet, `run` = 0) · `running` · `finished` · `cancelled` · `failed`.

### INV-10 Start reconciliation

`POST /api/reconciliation/start` → `202` Status. The run continues in the background (see §4.6).
`409` if a run is already in progress.

### INV-11 Cancel reconciliation

`POST /api/reconciliation/cancel` → `200` Status. `409` if no run is in progress.

## 6. order-service API

Common error body (checkout endpoints):

```json
{ "timestamp": "2026-12-01T10:15:30.123Z", "status": 409, "message": "Item 6 does not have 99 units in stock" }
```

The order endpoints (ORD-01..04) have no handler of their own. Their errors use Spring Boot's default
error body.

**Order line** (`ProductOrder`):

| Field | Type | Notes |
|---|---|---|
| `id` | integer | Generated |
| `productName` | string | For checkout lines: the item name at the time of the checkout |
| `price` | number | For checkout lines: the line amount before discounts (quantity × unit price). For direct orders: as entered. |
| `quantity` | integer | At least 1 |
| `checkoutId` | integer, nullable | Null for direct orders |
| `itemId` | integer, nullable | inventory-service item id. Null for direct orders. |

**Checkout**:

| Field | Type | Notes |
|---|---|---|
| `id` | integer | Generated |
| `customer` | string | Trimmed |
| `couponCode` | string, nullable | As sent |
| `status` | string | `PENDING`, `CONFIRMED`, `FAILED` |
| `units` | integer | Units in the basket |
| `subtotal`, `volumeDiscount`, `couponDiscount`, `tax`, `total` | number | Rounded to the cent; 0 unless confirmed |
| `failureReason` | string, nullable | `out of stock`, `invalid basket`, `inventory unavailable`, `internal error` |
| `createdAt` | string (ISO-8601) | |

### ORD-01 List order lines

`GET /api/orders` → `200` array of order lines. Consumers: Dashboard.

### ORD-02 Get order line

`GET /api/orders/{id}` → `200` order line, or `404` with an empty body. Consumers: none in this repository.

### ORD-03 Place direct order

`POST /api/orders`, body: order line without `id` (the dashboard sends `productName`, `price`).
A `quantity` below 1 is stored as 1. Returns `200` with the saved order line. Writes an
`order-trace` line. Does not reserve stock.

### ORD-04 Cancel direct order

`DELETE /api/orders/{id}` → `204`, or `404` if there is no such order. Writes an `order-trace` line.
Does not release stock.

### ORD-05 Check out a basket

`POST /api/checkout`

Request:

```json
{ "customer": "acme-corp", "couponCode": "WELCOME10",
  "lines": [ { "itemId": 1, "quantity": 2 } ] }
```

| Field | Rule |
|---|---|
| `customer` | Required, not blank |
| `couponCode` | Optional. Trimmed; case does not matter. |
| `lines` | 1 to 20 lines. Each needs an `itemId` and a `quantity` of at least 1. |

Price list rules applied:

| Rule | Value |
|---|---|
| Volume discount | Per basket line: 5–9 units 5 % off, 10 units or more 10 % off |
| Coupon | `WELCOME10` 10 % and `LOYAL15` 15 % off the amount after the volume discount; `FREESHIP` 5.00 off. No other code is accepted. |
| Tax | 8 % of the price after discounts |
| Rounding | Every amount to the cent |

Response `201`, the confirmed Checkout:

```json
{ "id": 1, "customer": "acme-corp", "couponCode": "WELCOME10", "status": "CONFIRMED", "units": 2,
  "subtotal": 2400.0, "volumeDiscount": 0.0, "couponDiscount": 240.0, "tax": 172.8, "total": 2332.8,
  "failureReason": null, "createdAt": "2026-12-01T10:15:30.123Z" }
```

| Status | When | Checkout record |
|---|---|---|
| `201` | Confirmed | `CONFIRMED` |
| `400` | Request invalid, or an item does not exist in inventory-service | None if the request itself is invalid; `FAILED` (`invalid basket`) for an unknown item |
| `409` | An item does not have enough stock | `FAILED` (`out of stock`) |
| `503` | inventory-service could not be reached after retries | `FAILED` (`inventory unavailable`) |
| `500` | Any other error | `FAILED` (`internal error`) |

Downstream calls: INV-06 for each line; INV-02 for each line once confirmed; INV-07 for each
reserved line if the checkout fails. A failed checkout is returned as an error, not as a Checkout;
it appears in ORD-06 with `status` `FAILED`.

### ORD-06 Recent checkouts

`GET /api/checkout` → `200` array of up to 20 Checkouts, newest first. Consumers: Dashboard.

### ORD-07 Get checkout

`GET /api/checkout/{id}` → `200` Checkout, or `404` with an empty body. Consumers: none in this repository.

### ORD-08 Customer summary

`GET /api/checkout/summary?customer={customer}` → `200`. The customer is matched ignoring case.
Totals count confirmed checkouts only.

```json
{ "customer": "acme-corp", "checkouts": 1, "confirmed": 1, "units": 2, "spent": 2332.8,
  "averageUnits": 2, "averageBasket": 2332.8 }
```

### ORD-09 Reprint packing slip

`POST /api/checkout/{id}/slip` → `200` `{ "checkout": 1, "printed": true }`.
`printed` is `false` when the slip was held: an item could not be looked up in inventory-service, or
has no bin. `400` if the checkout does not exist or was not confirmed.
Downstream calls: INV-02 for each order line.

### ORD-10 Health

`GET /actuator/health` → `200` `{"status":"UP"}`, or `503` `{"status":"DOWN"}`. Includes the database.

### ORD-11 Unified metrics

`GET /actuator/unified-metrics` → `200`:

```json
{ "application": { "jvm.memory.used": 1.2E8, "jvm.memory.max": 2.1E9, "jvm.threads.live": 31.0 },
  "infrastructure": { "container.id": "3f2c9a1b7d4e", "cpu.usage.total": 912345678,
                      "memory.usage": 268435456, "memory.limit": 8589934592 } }
```

When the Docker Engine cannot be reached, `infrastructure` is a string starting with
`Error fetching Docker stats:`. The call still returns `200`.

## 7. Data contracts and lineage

### 7.1 Item, as order-service reads it

`order-service` reads inventory-service's Item into `InventoryClient.StockItem`
(`id`, `name`, `quantity`, `unitPrice`, `bin`). Unknown fields are ignored.

| Field | Used by order-service for |
|---|---|
| `id` | `product_order.item_id`; the slip look-up |
| `name` | `product_order.product_name`; slip text |
| `quantity` | Not used |
| `unitPrice` | `PricingEngine` line price → `product_order.price` and the checkout amounts |
| `bin` | Packing slip "pick ... from bin"; the slip is held when it is blank |

### 7.2 Field lineage

| Data | System of record | Flows to | Through | When |
|---|---|---|---|---|
| Item name | `item.name` (inventory) | `product_order.product_name` (order) | INV-06 response | Copied at reservation; not updated later |
| Unit price | `item.unit_price` (inventory) | `product_order.price`, `checkouts.subtotal / volume_discount / coupon_discount / tax / total` (order) | INV-06 response → `PricingEngine.quote` | Copied at reservation; not updated later |
| Unit price | Supplier feed | `item.unit_price` | INV-08 | Each applied row |
| Warehouse bin | `item.bin` (inventory) | Packing slip (console) | INV-02 response | Read each time a slip is printed; not stored in order-service |
| Item id | `item.id` (inventory) | `product_order.item_id` (order) | Checkout request `lines[].itemId` | At checkout |
| Shelf quantity | `item.quantity` (inventory) | n/a | Changed by INV-03, INV-04, INV-06, INV-07, INV-08 | n/a |
| Checkout id | `checkouts.id` (order) | `stock_movement.reason` (inventory) | `checkout` parameter of INV-06 / INV-07 | Each reserve and release |
| Checkout id | `checkouts.id` (order) | `order-trace`, `order-audit`, packing slip, dock number | Logs / console | Each step |
| Supplier name | INV-08 `supplier` parameter | `stock_movement.reason` | n/a | Each applied row |

### 7.3 Table ownership

| Table | Owner | Written by | Read by |
|---|---|---|---|
| `item` | inventory-service | `InventoryApplication` (seed, create, update, delete), `StockService`, `SupplierFeedImporter` | `InventoryApplication`, `StockService`, `SupplierFeedImporter`, `StockReconciliation` |
| `stock_movement` | inventory-service | `InventoryApplication` (seed, create), `StockService`, `SupplierFeedImporter` | `StockReconciliation` (`ledgerStock`) |
| `checkouts` | order-service | `CheckoutWorkflow` | `CheckoutWorkflow`, `CheckoutController`, `CustomerSummary` |
| `product_order` | order-service | `OrderApplication` (seed, create, delete), `CheckoutWorkflow` | `OrderApplication`, `CheckoutWorkflow.reprintSlip` |

Both services use the same database (`shop`) through the same PgBouncer connection, but neither
reads the other's tables.

## 8. Error handling between services

`InventoryClient` settings: connect timeout 1 s, read timeout 3 s, up to 3 attempts, pause of
250 ms × attempt number. Only failures to reach the service are retried (connection refused,
unknown host, timeout). An HTTP response is never retried.

| Call | inventory-service answers | order-service does | Status returned by order-service |
|---|---|---|---|
| INV-06 reserve | `200` | Holds the line, continues | n/a |
| INV-06 reserve | `409` | `OutOfStockException`; releases held lines; checkout `FAILED` (`out of stock`) | ORD-05 `409` |
| INV-06 reserve | `404` | `InvalidCheckoutException`; releases held lines; checkout `FAILED` (`invalid basket`) | ORD-05 `400` |
| INV-06 reserve | Any other `4xx` / `5xx` | Releases held lines; checkout `FAILED` (`internal error`) | ORD-05 `500` |
| INV-06 reserve | Not reachable, 3 attempts | `InventoryUnavailableException`; releases held lines; checkout `FAILED` (`inventory unavailable`) | ORD-05 `503` |
| INV-07 release | Any error / not reachable | Logs `could not return {n} x '{item}' to stock, release them by hand`; continues with the next line | Unchanged (the original failure) |
| INV-02 item | `404`, any error, not reachable | Slip held (`ERROR lookup failed for item {id}` on the console) | ORD-05 `201` (still confirmed) · ORD-09 `200` `printed: false` |
| INV-02 item | `200` with blank `bin` | Slip held (`ERROR slip {id}: no bin location for {item}, slip held`) | ORD-05 `201` · ORD-09 `200` `printed: false` |

Time to give up on one call: about 1.5 s when the connection is refused or the host is unknown
(pauses only), about 4.5 s when connections time out, and about 10.5 s when inventory-service
accepts connections but does not answer. A failed checkout makes one such call for each line it has
to release, after the one that failed.

## 9. Failure impact by dependency

### 9.1 inventory-service unavailable

| Affected | Effect |
|---|---|
| INV-01..INV-12 | Unavailable |
| Dashboard | Cannot be loaded, because it is served by inventory-service. On a page that is already open, the order and checkout cards still work, because they call order-service directly. |
| ORD-05 Checkout | `503` after retries. The checkout is recorded `FAILED` (`inventory unavailable`). If inventory-service stopped after some lines were reserved, their release also fails and those units stay reserved until released by hand. |
| ORD-09 Reprint slip | `200` with `printed: false`; the slip is held |
| Checkouts confirmed just before the outage | Confirmed, but their slips are held if the item look-up fails |
| **Not affected** | ORD-01..04, ORD-06..08, ORD-10, ORD-11 |

### 9.2 order-service unavailable

| Affected | Effect |
|---|---|
| ORD-01..ORD-11 | Unavailable |
| Dashboard | The Order Service, Checkout, Customer summary and Reprint slip actions fail. Inventory, supplier feed and reconciliation still work. |
| Warehouse dock | No new packing slips |
| Checkout in progress when it stops | The checkout stays `PENDING`. Units already reserved in inventory-service are not released. |
| **Not affected** | INV-01..INV-12 |

### 9.3 Database path unavailable or saturated

This covers: `postgres` down, `pgbouncer` down, or PgBouncer's single server connection held by a
long-running transaction in either service (e.g. a stock reconciliation run).

| Affected | Effect |
|---|---|
| inventory-service | INV-01..INV-08 fail, after waiting up to 5 s for a connection. INV-10 is accepted (`202`), but the run fails or makes no progress. |
| order-service | ORD-01..ORD-09 fail. A checkout can fail at any step. If it fails after stock was reserved, the release calls fail too, because inventory-service also needs the database, and the checkout may stay `PENDING`. ORD-10 reports `DOWN`. |
| Dashboard | Every list and action fails except reconciliation status and cancel |
| **Not affected** | INV-09, INV-11, INV-12, ORD-11 |

Because both services share one server connection, this failure always affects both services
together, whichever service causes it.

### 9.4 Docker Engine unavailable

Only ORD-11 is affected: `infrastructure` reports an error string. Nothing else uses the Docker
Engine.

### 9.5 Summary

| Dependency fails | inventory-service | order-service | Dashboard |
|---|---|---|---|
| inventory-service | Down | Checkout (ORD-05) and reprint (ORD-09) fail or degrade; the rest works | Page cannot load |
| order-service | Unaffected | Down | Order and checkout actions fail |
| PgBouncer / Postgres / held connection | All database endpoints fail | All database endpoints fail | Nearly all actions fail |
| Docker Engine | Unaffected | ORD-11 degraded | Unaffected |

## 10. Change control

Breaking changes to the inventory-service endpoints that order-service calls must be released
together with order-service.

| Change on inventory-service | Breaks in order-service |
|---|---|
| Path or parameters of INV-06 (`units`, `checkout`) | ORD-05 (every checkout) |
| Status codes of INV-06 (`404`, `409`) | ORD-05 error mapping: out-of-stock and unknown items would become `500` |
| Path or parameters of INV-07 | ORD-05 compensation: units would stay reserved after failed checkouts |
| Path of INV-02 | ORD-05 and ORD-09 packing slips (held) |
| Renaming or removing Item `id` | ORD-05: every checkout fails with `500` |
| Renaming or removing Item `name` or `unitPrice` | ORD-05: lines are recorded without a name, or priced at 0, without an error |
| Renaming or removing Item `bin` | ORD-05 and ORD-09: every slip held |
| Adding Item fields | Nothing; unknown fields are ignored |

Changes to dashboard-only endpoints (INV-01, 03, 05, 08–11, ORD-01, 03–06, 08, 09) must be released
together with `inventory-service/src/main/resources/static/index.html`.
