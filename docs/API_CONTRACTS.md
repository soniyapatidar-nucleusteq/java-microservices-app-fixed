# API Contracts and Service Dependencies

| | |
|---|---|
| **System** | Java Microservices App (shop) |
| **Applies to** | `inventory-service` 0.0.1-SNAPSHOT, `order-service` 0.0.1-SNAPSHOT, `payment-service` 0.0.1-SNAPSHOT, `shipping-service` 0.0.1-SNAPSHOT, `loadgenerator` 0.0.1-SNAPSHOT, `load-tester` 0.0.1-SNAPSHOT, branch `main` |
| **Status** | Current |
| **Last reviewed** | 2026-12-17 |
| **Related** | [Architecture overview](DESIGN.md) · [Incident runbook](RUNBOOK.md) · [README](../README.md) |

### Revision history

| Version | Date | Change |
|---|---|---|
| 1.0 | 2026-12-01 | First version, written from the code on `main` |
| 1.1 | 2026-12-02 | Added `payment-service` (PAY-01..04, §11), `shipping-service` (SHP-01..06, §12) and `loadgenerator` (LG-01..03, §13); payment-service's call to order-service (D10); order-service's and shipping-service's two ways of calling inventory-service, plain or Resilience4j (ORD-12/13, SHP-05/06, §8); checkouts accepted as `PENDING` and shipments `QUEUED` while inventory-service is unavailable; the dashboard's Payment Service, Shipping Service and Customer traffic cards |
| 1.2 | 2026-12-17 | Added `load-tester` (LT-01..04, §14): a separate load test page that calls the shop services' APIs |

---

## 1. Purpose and scope

This document is the reference for every interface the five services expose and use:

- the request and response contract of each endpoint;
- who calls each endpoint (the dashboard, another service, or nobody in this repository);
- what each endpoint calls in turn: other services, database tables, and external systems;
- how data moves between the services;
- what is affected when each dependency fails.

Use it to judge the impact of changing an endpoint, and to understand what an outage affects.
Base URLs: `inventory-service` `http://<host>:8081`, `order-service` `http://<host>:8082`. Inside the
compose network, `order-service` calls `http://inventory-service:8081`.
`payment-service` is at `http://<host>:8083` and calls `http://order-service:8082`; `shipping-service`
is at `http://<host>:8084` and calls `http://inventory-service:8081`; `loadgenerator` is at
`http://<host>:8085` and calls all four. Their APIs are in §11, §12 and §13. Together they recreate an
inventory-service outage under customer traffic, with and without Resilience4j on the calls to
inventory-service (scenario 9 in
[LOG_SCENARIOS.md](../LOG_SCENARIOS.md#9-inventory-service-goes-down-three-cases)).

All APIs are JSON over HTTP, without versioning or authentication. Each controller allows any
origin (CORS `*`).

## 2. Interface inventory

| ID | Service | Method | Path | Purpose | Consumers |
|---|---|---|---|---|---|
| INV-01 | inventory | GET | `/api/items` | List all items | Dashboard (Inventory Service card, Check stock); **loadgenerator** (supplier, every 10 s) |
| INV-02 | inventory | GET | `/api/items/{id}` | Get one item | **order-service** (`PackingSlipPrinter` via `InventoryClient.getItem`); **shipping-service** (`ShippingService` via `InventoryClient.getItem`) |
| INV-03 | inventory | POST | `/api/items` | Add an item | Dashboard (Inventory Service card, Add) |
| INV-04 | inventory | PUT | `/api/items/{id}` | Correct an item's name, quantity or price | None in this repository (back-office API) |
| INV-05 | inventory | DELETE | `/api/items/{id}` | Remove an item | Dashboard (Inventory Service card, Delete) |
| INV-06 | inventory | POST | `/api/stock/{id}/reserve` | Reserve stock for a checkout | **order-service** (`CheckoutWorkflow.process` via `InventoryClient.reserve`) |
| INV-07 | inventory | POST | `/api/stock/{id}/release` | Return reserved stock | **order-service** (`CheckoutWorkflow.fail` via `InventoryClient.release`) |
| INV-08 | inventory | POST | `/api/supplier-feed` | Apply a supplier restock feed | Dashboard (Supplier restock feed card); **loadgenerator** (supplier `acme-wholesale`, restocks low items) |
| INV-09 | inventory | GET | `/api/reconciliation` | Reconciliation status | Dashboard (polled every 2 s) |
| INV-10 | inventory | POST | `/api/reconciliation/start` | Start a reconciliation run | Dashboard (Run reconciliation) |
| INV-11 | inventory | POST | `/api/reconciliation/cancel` | Cancel the running reconciliation | Dashboard (Cancel reconciliation) |
| INV-12 | inventory | GET | `/` | Operations dashboard page | Browser |
| ORD-01 | order | GET | `/api/orders` | List all order lines | Dashboard (Order Service card, Order lines) |
| ORD-02 | order | GET | `/api/orders/{id}` | Get one order line | None in this repository |
| ORD-03 | order | POST | `/api/orders` | Place a direct order | Dashboard (Order Service card, Order) |
| ORD-04 | order | DELETE | `/api/orders/{id}` | Cancel a direct order | Dashboard (Order Service card, Cancel) |
| ORD-05 | order | POST | `/api/checkout` | Check out a basket | Dashboard (Order Service card, Checkout, Place order); **loadgenerator** (shoppers) |
| ORD-06 | order | GET | `/api/checkout` | 20 most recent checkouts | None in this repository |
| ORD-07 | order | GET | `/api/checkout/{id}` | Get one checkout | **payment-service** (`PaymentService.capture` via `OrderClient.getCheckout`, every payment); Dashboard (Order Service card, Your checkouts, every 5 s) |
| ORD-08 | order | GET | `/api/checkout/summary` | A customer's checkout summary | Dashboard (Order Service card, Customer summary) |
| ORD-09 | order | POST | `/api/checkout/{id}/slip` | Reprint a packing slip | Dashboard (Your checkouts, Reprint slip) |
| ORD-10 | order | GET | `/actuator/health` | Health | Monitoring (none configured in this repository) |
| ORD-11 | order | GET | `/actuator/unified-metrics` | JVM and container metrics | Monitoring (none configured in this repository) |
| ORD-12 | order | GET | `/api/checkout/settings` | How checkout calls inventory-service, and the circuit breaker's state | Dashboard (Order Service card, Resilience4j checkbox and badge, every 5 s) |
| ORD-13 | order | PUT | `/api/checkout/settings` | Switch Resilience4j on the calls to inventory-service on or off | Dashboard (Order Service card, Resilience4j checkbox) |
| PAY-01 | payment | GET | `/api/payments` | 20 most recent payments | None in this repository |
| PAY-02 | payment | GET | `/api/payments/{id}` | Get one payment | None in this repository |
| PAY-03 | payment | POST | `/api/payments` | Take the payment for a checkout | Dashboard (Payment Service card, Take payment); **loadgenerator** (payers) |
| PAY-04 | payment | GET | `/actuator/health` | Health | Monitoring (none configured in this repository) |
| SHP-01 | shipping | GET | `/api/shipments` | 20 most recent shipments | None in this repository |
| SHP-02 | shipping | GET | `/api/shipments/{id}` | Get one shipment | Dashboard (Shipping Service card, refreshes your `QUEUED` shipments every 5 s) |
| SHP-03 | shipping | POST | `/api/shipments` | Book the shipment for a checkout | Dashboard (Shipping Service card, Book shipment); **loadgenerator** (warehouse workers) |
| SHP-04 | shipping | GET | `/actuator/health` | Health | Monitoring (none configured in this repository) |
| SHP-05 | shipping | GET | `/api/shipments/settings` | How shipping calls inventory-service, and the circuit breaker's state | Dashboard (Shipping Service card, Resilience4j checkbox and badge, every 5 s) |
| SHP-06 | shipping | PUT | `/api/shipments/settings` | Switch Resilience4j on the calls to inventory-service on or off | Dashboard (Shipping Service card, Resilience4j checkbox) |
| LG-01 | loadgenerator | GET | `/api/traffic` | Running or not, and what the simulated customers saw in the last 60 s | Dashboard (Customer traffic card, every 3 s) |
| LG-02 | loadgenerator | POST | `/api/traffic/start` | Start the simulated customers | Dashboard (Customer traffic card, Start customers) |
| LG-03 | loadgenerator | POST | `/api/traffic/stop` | Stop the simulated customers | Dashboard (Customer traffic card, Stop customers) |
| LT-01 | load-tester | GET | `/api/load-test/config` | Limits, services and ready-made endpoints | Load test page (on load) |
| LT-02 | load-tester | GET | `/api/load-test` | The running or last test: state, totals, per endpoint, chart, latest errors | Load test page (every 1 s) |
| LT-03 | load-tester | POST | `/api/load-test/start` | Start a load test | Load test page (Start load test) |
| LT-04 | load-tester | POST | `/api/load-test/stop` | Stop the running test | Load test page (Stop) |

order-service and shipping-service also expose `/actuator/circuitbreakers` (Resilience4j's breaker
state); nothing in this repository reads it. No service calls shipping-service or loadgenerator, and
only the dashboard and loadgenerator call payment-service. The dashboard keeps track of the checkouts
placed from the page and sends their basket (`basket`, from ORD-05 / ORD-07) to SHP-03.

## 3. Service dependency map

### 3.1 Diagram

```mermaid
flowchart LR
    ui([Dashboard<br/>browser])

    lg([loadgenerator :8085<br/>simulated customers])

    subgraph ORD[order-service :8082]
        o5["ORD-05 POST /api/checkout"]
        o7["ORD-07 GET /api/checkout/:id"]
        o9["ORD-09 POST /api/checkout/:id/slip"]
        oRest["ORD-01..04, ORD-06, ORD-08<br/>orders and checkout reads"]
        oSet["ORD-12, ORD-13<br/>Resilience4j setting (in memory)"]
        o10["ORD-10 /actuator/health"]
        o11["ORD-11 /actuator/unified-metrics"]
        oJob["PendingCheckouts<br/>every 10 s"]
    end

    subgraph INV[inventory-service :8081]
        i6["INV-06 POST /api/stock/:id/reserve"]
        i7["INV-07 POST /api/stock/:id/release"]
        i2["INV-02 GET /api/items/:id"]
        iRest["INV-01, INV-03..05, INV-08, INV-10<br/>items, supplier feed, reconciliation"]
        iMem["INV-09, INV-11<br/>reconciliation status / cancel"]
    end

    subgraph PAY[payment-service :8083]
        p3["PAY-03 POST /api/payments"]
        pRest["PAY-01, PAY-02 payment reads<br/>PAY-04 /actuator/health"]
    end

    subgraph SHP[shipping-service :8084]
        s3["SHP-03 POST /api/shipments"]
        sRest["SHP-01, SHP-02 shipment reads<br/>SHP-04 /actuator/health"]
        sSet["SHP-05, SHP-06<br/>Resilience4j setting (in memory)"]
        sJob["bookQueued<br/>every 10 s"]
    end

    db[("PgBouncer :6432<br/>→ Postgres 'shop'<br/>(1 server connection)")]
    dk[["Docker Engine API"]]

    ui --> o5 & o7 & o9 & oRest & oSet
    ui --> iRest & iMem
    ui --> p3
    ui --> s3 & sRest & sSet
    ui -- "LG-01..03" --> lg
    lg -- "shoppers" --> o5
    lg -- "payers" --> p3
    lg -- "warehouse" --> s3
    lg -- "supplier: INV-01, INV-08" --> iRest
    p3 -- "every payment" --> o7
    o5 -- "each basket line<br/>(plain or Resilience4j)" --> i6
    oJob -- "PENDING checkouts" --> i6
    o5 -- "on failure, each reserved line" --> i7
    o5 -- "each order line (packing slip)" --> i2
    o9 -- "each order line" --> i2
    s3 -- "each shipment line<br/>(plain or Resilience4j)" --> i2
    sJob -- "QUEUED shipments" --> i2
    o5 & o7 & o9 & oRest & o10 & oJob --> db
    i6 & i7 & i2 & iRest --> db
    p3 & pRest --> db
    s3 & sRest & sJob --> db
    o11 --> dk
```

The arrows from order-service and shipping-service to inventory-service go through each service's
`InventoryClient`, in one of two ways that can be switched while the service runs (ORD-13, SHP-06):
plain HTTP with no read timeout, or Resilience4j (2 s timeout and the circuit breaker `inventory`).
See §8.

### 3.2 Dependency register

Each row is one dependency between components.

| # | Consumer | Provider | Interface | Called from | When | Mode | Criticality to the consumer |
|---|---|---|---|---|---|---|---|
| D1 | Dashboard | inventory-service | INV-01, 03, 05, 08–12 | `static/index.html` | User actions; INV-09 every 2 s | Sync HTTP from browser | Inventory, feed and reconciliation cards |
| D2 | Dashboard | order-service | ORD-01, 03–05, 07–09, 12, 13 | `static/index.html` | User actions; ORD-07 (your checkouts) and ORD-12 every 5 s | Sync HTTP from browser (cross-origin, port 8082) | Order Service card: checkout, your checkouts, order lines, summary, reprint, Resilience4j checkbox |
| D3 | order-service | inventory-service | INV-06 reserve | `CheckoutWorkflow.process` → `InventoryClient.reserve` | Each basket line, in order, before pricing; again by `PendingCheckouts` for a checkout accepted as `PENDING` | Sync HTTP. Plain: no read timeout, unreachable retried. Resilience4j: 2 s timeout, circuit breaker. | **Critical**. Plain: no checkout without it, and a hung inventory-service holds a request thread for ever. Resilience4j: degrading, the checkout is accepted as `PENDING` |
| D4 | order-service | inventory-service | INV-07 release | `CheckoutWorkflow.fail` / `hold` → `InventoryClient.release` | Each line already reserved, when a checkout fails or is put on hold | As D3 | Compensation: when it fails, units stay reserved until released by hand |
| D5 | order-service | inventory-service | INV-02 item | `PackingSlipPrinter.print` → `InventoryClient.getItem` | Each order line, after a checkout is confirmed (ORD-05, `PendingCheckouts`) and on reprint (ORD-09) | As D3 | Degrading: the slip is held; the checkout result is unchanged |
| D6 | inventory-service | PgBouncer → Postgres | JDBC (`inventory-pool`) | Repositories | Every database call | Sync | **Critical** for INV-01..08 and the INV-10 run |
| D7 | order-service | PgBouncer → Postgres | JDBC (`order-pool`) | Repositories | Every database call | Sync | **Critical** for ORD-01..09; ORD-10 reports it |
| D8 | PgBouncer | Postgres | One server connection | n/a | Lent to one transaction at a time | Sync | **Critical**: the only path to the database |
| D9 | order-service | Docker Engine | `/var/run/docker.sock`, container stats | `UnifiedMetricsEndpoint.getUnifiedMetrics` | Each ORD-11 call | Sync | ORD-11 only |
| D10 | payment-service | order-service | ORD-07 checkout | `PaymentService.capture` → `OrderClient.getCheckout` | Every payment (PAY-03), before it is saved | Sync HTTP: 1 s to connect, 3 s for the answer, no retries | **Critical**: the amount and the customer come from it; no payment without an answer |
| D11 | shipping-service | inventory-service | INV-02 item | `ShippingService.book` / `bookQueued` → `InventoryClient.getItem` | Each line of each shipment (SHP-03), before it is booked; again every 10 s for a `QUEUED` shipment | As D3 | **Critical**. Plain: no shipment without it, and a hung inventory-service holds a request thread for ever. Resilience4j: degrading, the shipment is `QUEUED` |
| D12 | payment-service | PgBouncer → Postgres | JDBC (`payment-pool`) | Repositories | Every database call | Sync | **Critical** for PAY-01..03; PAY-04 reports it |
| D13 | shipping-service | PgBouncer → Postgres | JDBC (`shipping-pool`) | Repositories | Every database call | Sync | **Critical** for SHP-01..03; SHP-04 reports it |
| D14 | Dashboard | payment-service | PAY-03 | `static/index.html` | User actions | Sync HTTP from browser (cross-origin, port 8083) | Payment Service card |
| D15 | Dashboard | shipping-service | SHP-02, 03, 05, 06 | `static/index.html` | User actions; SHP-02 (your queued shipments) and SHP-05 every 5 s | Sync HTTP from browser (cross-origin, port 8084) | Shipping Service card |
| D16 | Dashboard | loadgenerator | LG-01..03 | `static/index.html` | LG-01 every 3 s; Start / Stop | Sync HTTP from browser (cross-origin, port 8085) | Customer traffic card |
| D17 | loadgenerator | order-service, payment-service, shipping-service, inventory-service | ORD-05, PAY-03, SHP-03, INV-01, INV-08 | `CustomerTraffic` | All the time while running (§13) | Sync HTTP, 5 s per call | None: it is a simulation; its failures are counted, not retried for ever |

`inventory-service` calls no other service, and no service calls `shipping-service` or
`loadgenerator`. The service-to-service calls are: `order-service` → `inventory-service` (D3–D5),
`shipping-service` → `inventory-service` (D11), `payment-service` → `order-service` (D10), and the
simulated customers of `loadgenerator` (D17). payment-service never calls inventory-service; it depends
on it only through order-service.

### 3.3 Endpoint dependency matrix

What each endpoint uses downstream. R = read, W = write. The third column also names the calls to
other services where an endpoint makes them (PAY-03 calls order-service; loadgenerator calls all).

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
| ORD-05 | `CheckoutController.checkout` → `CheckoutWorkflow.run` → `process` | INV-06 per line; INV-02 per line (slip); INV-07 per reserved line on failure or hold | `checkouts` W, `product_order` W | `order-trace`, `order-audit`, console: packing slip |
| ORD-06 | `CheckoutController.recent` → `CheckoutWorkflow.recent` | n/a | `checkouts` R | n/a |
| ORD-07 | `CheckoutController.one` | n/a | `checkouts` R | n/a |
| ORD-08 | `CheckoutController.summary` → `CustomerSummary.of` | n/a | `checkouts` R | n/a |
| ORD-09 | `CheckoutController.reprintSlip` → `CheckoutWorkflow.reprintSlip` → `PackingSlipPrinter.print` | INV-02 per line | `checkouts` R, `product_order` R | Console: packing slip |
| ORD-10 | Spring Boot actuator | n/a | Database health check | n/a |
| ORD-11 | `UnifiedMetricsEndpoint.getUnifiedMetrics` | n/a | none | Docker Engine API |
| ORD-12 | `CheckoutController.settings` | n/a | none (in memory) | n/a |
| ORD-13 | `CheckoutController.updateSettings` → `InventoryClient.setResilience4j` | n/a | none (in memory) | Log line |
| `PendingCheckouts.retry` (every 10 s) | `CheckoutWorkflow.process` | As ORD-05, for each checkout accepted as `PENDING` | `checkouts` R/W, `product_order` W | As ORD-05 |
| PAY-01 | `PaymentController.recent` → `PaymentService.recent` | n/a | `payment` R | n/a |
| PAY-02 | `PaymentController.one` | n/a | `payment` R | n/a |
| PAY-03 | `PaymentController.capture` → `PaymentService.capture` | order-service ORD-07 (no call to inventory-service) | `payment` R/W | n/a |
| PAY-04 | Spring Boot actuator | n/a | Database health check | n/a |
| SHP-01 | `ShipmentController.recent` → `ShippingService.recent` | n/a | `shipment` R | n/a |
| SHP-02 | `ShipmentController.one` | n/a | `shipment` R | n/a |
| SHP-03 | `ShipmentController.book` → `ShippingService.book` | INV-02 per line | `shipment` R/W | n/a |
| SHP-04 | Spring Boot actuator | n/a | Database health check | n/a |
| SHP-05 | `ShipmentController.settings` | n/a | none (in memory) | n/a |
| SHP-06 | `ShipmentController.updateSettings` → `InventoryClient.setResilience4j` | n/a | none (in memory) | Log line |
| `ShippingService.bookQueued` (every 10 s) | `ShippingService` | INV-02 per line of each `QUEUED` shipment | `shipment` R/W | n/a |
| LG-01 | `TrafficController.status` → `TrafficStats.lastMinute` | n/a | none (in memory) | n/a |
| LG-02, LG-03 | `TrafficController.start` / `stop` → `CustomerTraffic` | While running: ORD-05, PAY-03, SHP-03, INV-01, INV-08 | none | Log line |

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
Dashboard / loadgenerator ── POST /api/checkout ──► order-service CheckoutController.checkout
  └─ CheckoutWorkflow.run
       ├─ validate request                                  (no writes when it fails)
       ├─ CheckoutRepository.save                           checkouts: insert PENDING (with basket "5x1,7x2")
       ├─ CheckoutWorkflow.process: the steps below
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
CheckoutController answers 201 (CONFIRMED), or 202 (PENDING, see §4.2)
```

Every call to inventory-service goes through `InventoryClient`, plain or with Resilience4j (§8).
`InventoryClient` remembers every item inventory-service returns, with its price, for the fallback in
§4.2.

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

inventory-service unavailable while Resilience4j is on ─► CheckoutWorkflow.hold   (fallback)
  ├─ release the lines already reserved (as above)
  ├─ price the basket from InventoryClient's last known prices
  │    (an item never seen before: no fallback, CheckoutWorkflow.fail as above, 503)
  ├─ Checkout.hold(quote, "waiting for inventory-service"); save   checkouts: PENDING, priced
  └─ WARN "Checkout {id} accepted as PENDING (fallback) ..."; order-trace step outcome "pending"
then CheckoutController answers 202 with the PENDING checkout

PendingCheckouts.retry, every 10 s (not while the circuit breaker is open):
  for each PENDING checkout with a pendingReason, oldest first:
       CheckoutWorkflow.process(checkout, basket)            as §4.1: reserve, price, record, confirm
       still unavailable ─► stays PENDING, stop this round
       confirmed ─► INFO "Checkout {id} confirmed after waiting for inventory-service"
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
ORD-07 → CheckoutRepository.findById      (called by payment-service for every payment)
ORD-08 → CustomerSummary.of       → CheckoutRepository.findByCustomerIgnoreCase
```

### 4.9 Payment: PAY-03

```
Dashboard / loadgenerator ── POST /api/payments {checkoutId} ──► payment-service PaymentController.capture
  └─ PaymentService.capture
       ├─ checkoutId present; not paid before                (no writes when it fails)
       ├─ OrderClient.getCheckout ── GET /api/checkout/{id} ──► order-service CheckoutController.one
       │         checkouts: read (status, total, customer)
       │    no answer within 3 s / not reachable ─► ERROR, 503
       ├─ FAILED ─► ERROR "Payment for checkout {id} failed: the order could not be placed", 422
       ├─ total 0 (still being processed) ─► 409
       └─ PaymentRepository.save                            payment: insert (amount and customer from order-service)
```

payment-service never calls inventory-service.

### 4.10 Shipment: SHP-03

```
Dashboard / loadgenerator ── POST /api/shipments ──► shipping-service ShipmentController.book
  └─ ShippingService.book
       ├─ validate request; one shipment per checkout        (no writes when it fails)
       ├─ for each line:
       │    InventoryClient.getItem ── GET /api/items/{id} ──► inventory-service
       │         InventoryApplication.getOne                 item: read (name, bin)
       ├─ ShipmentRepository.save                           shipment: insert BOOKED (pick list), 201
       └─ inventory-service unavailable while Resilience4j is on (fallback):
            ShipmentRepository.save                         shipment: insert QUEUED (no pick list), 202

ShippingService.bookQueued, every 10 s (not while the circuit breaker is open):
  for each QUEUED shipment, oldest first: look the lines up again ─► BOOKED; stop at the first that fails
```

### 4.11 Simulated customers: loadgenerator

```
shoppers (8)    POST /api/checkout (one item, 1-2 units) ──► order-service; think 3-6 s
                201 / 202 ─► the checkout is paid 10-30 s later
payers (3)      POST /api/payments {checkoutId} ──► payment-service
                201 ─► shipped 5-15 s later; 409 or failure ─► tried again 2-5 s later (at most 20 attempts)
warehouse (3)   POST /api/shipments ──► shipping-service; failure ─► tried again 2-5 s later
supplier (1)    every 10 s: GET /api/items, then POST /api/supplier-feed?supplier=acme-wholesale
                with 40 more of every item below 25 ──► inventory-service
every call gives up after 5 s; the outcome of each is counted for LG-01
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

`GET /api/items` → `200` array of Item. Consumers: Dashboard; loadgenerator's supplier (every 10 s,
uses `name`, `quantity`, `unitPrice`).

### INV-02 Get item

`GET /api/items/{id}`

| | |
|---|---|
| Success | `200` Item |
| Errors | `404` `InventoryNotFoundException` |
| Consumers | order-service `InventoryClient.getItem`, from `PackingSlipPrinter.print` (ORD-05, ORD-09). Uses `id`, `name`, `unitPrice` (remembered for the `PENDING` fallback), `bin`. shipping-service `InventoryClient.getItem`, from `ShippingService.book` and `bookQueued` (SHP-03, once per line). Uses `name`, `bin`; relies on `404`. |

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
| Consumers | order-service `InventoryClient.reserve`, from `CheckoutWorkflow.process` (ORD-05 and `PendingCheckouts`). Uses `id`, `name`, `unitPrice`; relies on `404` and `409`. |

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
| Consumers | order-service `InventoryClient.release`, from `CheckoutWorkflow.fail` and `hold` |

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
| Consumers | Dashboard; loadgenerator's supplier (`acme-wholesale`, header row, 40 units of each item below 25, current price with a `.` decimal point) |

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
| `status` | string | `PENDING`, `CONFIRMED`, `FAILED`. `PENDING` is either in progress, or accepted by the fallback (then `pendingReason` is set) |
| `units` | integer | Units in the basket |
| `subtotal`, `volumeDiscount`, `couponDiscount`, `tax`, `total` | number | Rounded to the cent; 0 unless confirmed or accepted by the fallback (priced from the last known prices) |
| `failureReason` | string, nullable | `out of stock`, `invalid basket`, `internal error`, or why inventory-service could not be used: `inventory-service not reachable`, `inventory-service did not answer`, `circuit breaker open` |
| `pendingReason` | string, nullable | `waiting for inventory-service` while a checkout accepted by the fallback waits for its stock; null otherwise |
| `basket` | string | The basket as ordered, `{itemId}x{units}` per line, comma-separated, e.g. `5x1,7x2` |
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
  "failureReason": null, "pendingReason": null, "basket": "1x2", "createdAt": "2026-12-01T10:15:30.123Z" }
```

| Status | When | Checkout record |
|---|---|---|
| `201` | Confirmed | `CONFIRMED` |
| `202` | Resilience4j is on and inventory-service is unavailable: accepted by the fallback, priced from the last known prices; the stock is reserved later by `PendingCheckouts` | `PENDING` (`pendingReason` `waiting for inventory-service`) |
| `400` | Request invalid, or an item does not exist in inventory-service | None if the request itself is invalid; `FAILED` (`invalid basket`) for an unknown item |
| `409` | An item does not have enough stock | `FAILED` (`out of stock`) |
| `503` | inventory-service could not be used: not reachable after retries (Resilience4j off), or, with Resilience4j on, unavailable and an item has no known price | `FAILED` (`inventory-service not reachable`, `inventory-service did not answer` or `circuit breaker open`) |
| `500` | Any other error | `FAILED` (`internal error`) |

The `503` body names the cause and the checkout that was recorded as `FAILED`:

```json
{ "timestamp": "2026-12-01T12:50:41.199Z", "status": 503,
  "message": "The order could not be placed: inventory-service not reachable. Please try again shortly.",
  "checkout": 1585 }
```

Downstream calls: INV-06 for each line; INV-02 for each line once confirmed; INV-07 for each
reserved line if the checkout fails or is put on hold. A failed checkout is returned as an error,
not as a Checkout; it appears in ORD-06 and ORD-07 with `status` `FAILED`.

With Resilience4j off and inventory-service hung (accepting connections but not answering), the call
never returns: the request holds one of order-service's 16 request threads until inventory-service
answers (§8, §9.1).

### ORD-06 Recent checkouts

`GET /api/checkout` → `200` array of up to 20 Checkouts, newest first. Consumers: none in this
repository.

### ORD-07 Get checkout

`GET /api/checkout/{id}` → `200` Checkout, or `404` with an empty body.
Consumers: payment-service `OrderClient.getCheckout`, for every payment (PAY-03); uses `status`,
`total` and `customer`, and relies on `404`. Dashboard (Your checkouts: each checkout placed from the
page, every 5 s).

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

### ORD-12 Resilience4j setting

`GET /api/checkout/settings` → `200` Settings. Served from memory; no database access.

```json
{ "resilience4j": false, "circuitBreaker": "CLOSED" }
```

`resilience4j`: whether checkout calls inventory-service through Resilience4j (§8).
`circuitBreaker`: the state of the circuit breaker `inventory`, `CLOSED`, `OPEN` or `HALF_OPEN`.
Consumers: Dashboard (Order Service card, checkbox and badge, every 5 s).

### ORD-13 Switch Resilience4j

`PUT /api/checkout/settings`, body `{ "resilience4j": true }`.

| | |
|---|---|
| Success | `200` Settings as they now are |
| Errors | `400` `Send resilience4j: true or false` when the body has no `resilience4j` |
| Behaviour | Applies to the calls that follow. Held in memory only: when order-service restarts, it goes back to `INVENTORY_RESILIENCE4J` (default `false`). |
| Side effects | `InventoryClient` logs `Calls to inventory-service changed: Resilience4j (2 s timeout, circuit breaker 'inventory', fallback) (was: plain HTTP, no read timeout)`, or the reverse |
| Consumers | Dashboard (Order Service card, checkbox) |

## 7. Data contracts and lineage

### 7.1 Item, as order-service reads it

`order-service` reads inventory-service's Item into `InventoryClient.StockItem`
(`id`, `name`, `quantity`, `unitPrice`, `bin`). Unknown fields are ignored.

| Field | Used by order-service for |
|---|---|
| `id` | `product_order.item_id`; the slip look-up |
| `name` | `product_order.product_name`; slip text |
| `quantity` | Not used |
| `unitPrice` | `PricingEngine` line price → `product_order.price` and the checkout amounts. Also remembered in memory, per item, to price a checkout accepted as `PENDING` while inventory-service is unavailable |
| `bin` | Packing slip "pick ... from bin"; the slip is held when it is blank |

shipping-service reads the same Item into its own `InventoryClient.StockItem` and uses `name` and `bin`
(pick list). payment-service does not read Items.

### 7.1a Checkout, as payment-service reads it

payment-service reads order-service's Checkout (ORD-07) into `OrderClient.Checkout` (`id`, `customer`,
`status`, `total`). Unknown fields are ignored.

| Field | Used by payment-service for |
|---|---|
| `status` | `FAILED`: the payment fails (`422`, "the order could not be placed"). Copied to `payment.order_status` |
| `total` | `payment.amount`. 0 (not priced yet): `409` |
| `customer` | `payment.customer` |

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
| Unit price | `item.unit_price` (inventory) | `checkouts` amounts of a checkout accepted as `PENDING` (order) | Last INV-06 / INV-02 response, remembered in memory | When inventory-service is unavailable; lost when order-service restarts |
| Checkout total, customer, status | `checkouts` (order) | `payment.amount`, `payment.customer`, `payment.order_status` (payment) | ORD-07 response | When the payment is taken; not updated later |
| Item name, warehouse bin | `item.name`, `item.bin` (inventory) | `shipment.pick_list` (shipping) | INV-02 response | Copied when the shipment is booked (or later, for a `QUEUED` one); not updated later |
| Checkout id, basket | `checkouts.id`, `checkouts.basket` (order) | `shipment.checkout_id`, `shipment.basket` (shipping) | Dashboard / loadgenerator → SHP-03 request | When the shipment is booked; not checked with order-service |
| Checkout id | `checkouts.id` (order) | `payment.checkout_id` (payment) | PAY-03 request | When the payment is taken; checked with order-service (ORD-07) |

### 7.3 Table ownership

| Table | Owner | Written by | Read by |
|---|---|---|---|
| `item` | inventory-service | `InventoryApplication` (seed, create, update, delete), `StockService`, `SupplierFeedImporter` | `InventoryApplication`, `StockService`, `SupplierFeedImporter`, `StockReconciliation` |
| `stock_movement` | inventory-service | `InventoryApplication` (seed, create), `StockService`, `SupplierFeedImporter` | `StockReconciliation` (`ledgerStock`) |
| `checkouts` | order-service | `CheckoutWorkflow` (also for `PendingCheckouts`) | `CheckoutWorkflow`, `CheckoutController`, `CustomerSummary`, `PendingCheckouts` |
| `product_order` | order-service | `OrderApplication` (seed, create, delete), `CheckoutWorkflow` | `OrderApplication`, `CheckoutWorkflow.reprintSlip` |
| `payment` | payment-service | `PaymentService.capture` | `PaymentService` (recent, one payment per checkout), `PaymentController.one` |
| `shipment` | shipping-service | `ShippingService.book`, `ShippingService.bookQueued` | `ShippingService` (recent, one shipment per checkout, queued), `ShipmentController.one` |

All four shop services use the same database (`shop`) through the same PgBouncer connection, but none
reads another's tables. loadgenerator has no database.

## 8. Error handling between services

order-service and shipping-service each call inventory-service through their own `InventoryClient`,
in one of two ways. Which one is set at startup by `INVENTORY_RESILIENCE4J` (default `false`) and can
be switched while the service runs (ORD-13, SHP-06).

| | Plain (default) | Resilience4j |
|---|---|---|
| Connect timeout | 1 s | 1 s |
| Read timeout | **None**: the call waits for as long as inventory-service takes to answer | 2 s |
| Retries | Up to 3 attempts, pause of 250 ms × attempt number, only when inventory-service cannot be reached (connection refused, unknown host, connect timeout) | None |
| Circuit breaker | None | `inventory`: opens when at least half of the last 10 calls (at least 5) failed; while open, calls fail at once without reaching inventory-service; after 15 s, 2 trial calls (`HALF_OPEN`). Only "no answer / not reachable" and `5xx` count as failures; `404` and `409` are normal answers |
| When inventory-service cannot be used | The request fails (`503`) | Fallback: checkout `PENDING` (`202`), shipment `QUEUED` (`202`) |

An HTTP response is never retried. The error says what went wrong, and the short reason goes on the
checkout (`failureReason`) and into the `503` message:

| What happened | Message (order-service; shipping-service says `look up` instead of `reserve`) | Short reason |
|---|---|---|
| Plain, not reachable after 3 attempts | `inventory-service is not reachable: could not reserve item 5 after 3 attempts (UnknownHostException: inventory-service)`; each attempt WARN `inventory-service is not reachable to reserve item 5 (attempt 1/3): UnknownHostException: inventory-service` | `inventory-service not reachable` |
| Resilience4j, no answer within 2 s | `inventory-service did not answer within 2 s to reserve item 5` | `inventory-service did not answer` |
| Resilience4j, not reachable | `inventory-service is not reachable to reserve item 5 (UnknownHostException: inventory-service)` | `inventory-service not reachable` |
| Resilience4j, breaker open | `circuit breaker 'inventory' is OPEN, inventory-service was not called to reserve item 5` | `circuit breaker open` |

The breaker's changes of state are logged WARN `Circuit breaker 'inventory' moved from CLOSED to OPEN`
(and `OPEN to HALF_OPEN`, `HALF_OPEN to CLOSED`).

| Call | inventory-service answers | order-service does | Status returned by order-service |
|---|---|---|---|
| INV-06 reserve | `200` | Holds the line, continues | n/a |
| INV-06 reserve | `409` | `OutOfStockException`; releases held lines; checkout `FAILED` (`out of stock`) | ORD-05 `409` |
| INV-06 reserve | `404` | `InvalidCheckoutException`; releases held lines; checkout `FAILED` (`invalid basket`) | ORD-05 `400` |
| INV-06 reserve | Any other `4xx` / `5xx` | Releases held lines; checkout `FAILED` (`internal error`) | ORD-05 `500` |
| INV-06 reserve | Plain: not reachable, 3 attempts | `InventoryUnavailableException`; ERROR `Checkout {id} could not be placed, failed at reserve-stock: ...`; releases held lines; checkout `FAILED` (`inventory-service not reachable`) | ORD-05 `503`, with the checkout id |
| INV-06 reserve | Plain: hung (connects, never answers) | Waits; the request thread is held until inventory-service answers | None while it waits |
| INV-06 reserve | Resilience4j: no answer in 2 s, not reachable, or breaker open | Fallback: releases held lines; checkout `PENDING`, priced from the last known prices; WARN `Checkout {id} accepted as PENDING (fallback) ...`. If an item has no known price: as plain, `FAILED` with the short reason | ORD-05 `202` (or `503`) |
| INV-07 release | Any error / not reachable | Logs `could not return {n} x '{item}' to stock, release them by hand`; continues with the next line | Unchanged (the original failure) |
| INV-02 item | `404`, any error, not reachable | Slip held (`ERROR lookup failed for item {id}` on the console) | ORD-05 `201` (still confirmed) · ORD-09 `200` `printed: false` |
| INV-02 item | `200` with blank `bin` | Slip held (`ERROR slip {id}: no bin location for {item}, slip held`) | ORD-05 `201` · ORD-09 `200` `printed: false` |

Time to give up on one call:

| inventory-service | Plain | Resilience4j |
|---|---|---|
| Stopped (unknown host, connection refused) | about 1.5 s (pauses only) | at once |
| Stopped, first seconds (connections time out) | about 4.5 s | about 1 s, then at once once the breaker opens |
| Hung (Docker pause: connects, never answers) | **never**: the call waits for ever | 2 s, then at once once the breaker opens (about 10 s under customer traffic) |

A failed checkout makes one such call for each line it has to release, after the one that failed.
Each waiting call holds one of order-service's (or shipping-service's) 16 request threads
(`server.tomcat.threads.max=16`). Tomcat's stuck-thread detector logs every thread busy with the same
request for more than 10 s: WARN `o.a.c.valves.StuckThreadDetectionValve` `Thread [http-nio-8082-exec-1]
... has been active for [14,255] milliseconds ... to serve the same request for
[http://order-service:8082/api/checkout] and may be stuck ... There is/are [N] thread(s) in total that
are monitored by this Valve and may be stuck.`, with the thread's stack trace.

shipping-service calls only INV-02, once per line, and stops at the first line that fails. Nothing is
saved when a shipment fails.

| Caller | inventory-service answers | shipping-service does | Status returned |
|---|---|---|---|
| shipping-service | `200` for every line | Saves the shipment `BOOKED` with its pick list | SHP-03 `201` |
| shipping-service | `404` for a line | `InvalidShipmentException` | SHP-03 `400` "There is no inventory item {id}" |
| shipping-service | Any other `4xx` / `5xx` | No handler | SHP-03 `500` |
| shipping-service | Plain: not reachable, 3 attempts | ERROR `Shipment for checkout {id} not booked: inventory-service is not reachable: ...` with the stack trace | SHP-03 `503` "The shipment could not be booked: inventory-service not reachable. Please try again shortly." |
| shipping-service | Plain: hung | Waits; the request thread is held | None while it waits |
| shipping-service | Resilience4j: no answer in 2 s, not reachable, or breaker open | Fallback: saves the shipment `QUEUED`; WARN `Shipment {id} for checkout {id} QUEUED (fallback): ...`; `bookQueued` books it later | SHP-03 `202` |

payment-service calls only order-service (ORD-07), with its own `OrderClient`: connect timeout 1 s,
read timeout 3 s, no retries, no circuit breaker.

| order-service answers | payment-service does | Status returned by payment-service |
|---|---|---|
| `200`, `CONFIRMED` or `PENDING` with a total | Saves the payment (amount, customer, order status from the checkout) | PAY-03 `201` |
| `200`, `FAILED` | ERROR `Payment for checkout {id} failed: the order could not be placed` | PAY-03 `422` "Payment failed: the order for checkout {id} could not be placed" |
| `200`, total 0 (still being processed) | `CheckoutNotReadyException` | PAY-03 `409` "Checkout {id} is still being processed, pay it shortly" |
| `404` | `InvalidPaymentException` | PAY-03 `400` "There is no checkout {id}" |
| No answer within 3 s | ERROR `Payment for checkout {id} failed: order-service did not answer within 3 s about checkout {id}` with the stack trace (`SocketTimeoutException: Read timed out`) | PAY-03 `503` "Payment failed: order-service did not answer within 3 s. Please try again shortly." |
| Not reachable | ERROR `Payment for checkout {id} failed: order-service is not reachable to look up checkout {id} (...)` | PAY-03 `503` "Payment failed: order-service not reachable. Please try again shortly." |

payment-service names only order-service in its errors: when a checkout failed because
inventory-service was not reachable, payment-service says that the order could not be placed.

## 9. Failure impact by dependency

### 9.1 inventory-service unavailable

What happens depends on how inventory-service is unavailable, and on whether order-service and
shipping-service call it with Resilience4j (§8). In every case INV-01..INV-12 are unavailable, and the
dashboard cannot be loaded, because it is served by inventory-service; on a page that is already open,
the Order, Payment, Shipping and Customer traffic cards keep working, because they call ports 8082-8085
directly.

**Stopped (crashed), Resilience4j off**

| Affected | Effect |
|---|---|
| ORD-05 Checkout | `503` "The order could not be placed: inventory-service not reachable" after about 1.5-6 s. The checkout is recorded `FAILED` (`inventory-service not reachable`). If inventory-service stopped after some lines were reserved, their release also fails and those units stay reserved until released by hand. |
| ORD-09 Reprint slip | `200` with `printed: false`; the slip is held |
| PAY-03 Take payment | Works for checkouts confirmed before the outage. For a checkout that failed: `422` "Payment failed: the order for checkout {id} could not be placed" |
| SHP-03 Book shipment | `503` "The shipment could not be booked: inventory-service not reachable"; nothing is saved |
| order-service, shipping-service | Keep answering: calls fail fast, so no request thread is held |
| **Not affected** | ORD-01..04, ORD-06..08, ORD-10..13, PAY-01, PAY-02, PAY-04, SHP-01, SHP-02, SHP-04..06, LG-01..03 |

**Hung (Docker pause: accepts connections, never answers), Resilience4j off**

| Affected | Effect |
|---|---|
| ORD-05 Checkout | Never answers: each call waits for ever and holds one of order-service's 16 request threads |
| order-service, every endpoint | Under customer traffic, within about 30-60 s no request thread is left: every endpoint stops answering, ORD-10 included. Tomcat logs the stuck threads (§8). |
| PAY-03 Take payment | `503` "Payment failed: order-service did not answer within 3 s" once order-service has no free thread, although payment-service itself and its call do not involve inventory-service |
| SHP-03 Book shipment | Never answers; shipping-service runs out of its 16 request threads the same way |
| After Docker resume | The waiting calls are answered; everything works again within about a minute. Checkouts and shipments whose callers had given up are completed anyway, so a retry by the caller can be refused as a duplicate. |

**Hung, Resilience4j on**

| Affected | Effect |
|---|---|
| ORD-05 Checkout | `202`: accepted as `PENDING`, priced from the last known prices (2 s per call until the circuit breaker opens, then at once). A checkout with an item order-service has never seen fails with `503`. |
| SHP-03 Book shipment | `202`: saved `QUEUED`, without a pick list |
| PAY-03 Take payment | Works, also for `PENDING` checkouts (`orderStatus` `PENDING`) |
| ORD-12, SHP-05 | `circuitBreaker` `OPEN` within about 10 s under customer traffic |
| After Docker resume | Within about 30 s the breakers close; `PendingCheckouts` confirms the `PENDING` checkouts and `bookQueued` books the `QUEUED` shipments |

PAY-04 and SHP-04 stay `UP` in every case: they do not include inventory-service. ORD-10 stays `UP`
unless order-service has no request thread left to answer it.

Scenario 9 in [LOG_SCENARIOS.md](../LOG_SCENARIOS.md#9-inventory-service-goes-down-three-cases) recreates
these three cases from the dashboard.

### 9.2 order-service unavailable

| Affected | Effect |
|---|---|
| ORD-01..ORD-13 | Unavailable |
| PAY-03 Take payment | `503` "Payment failed: order-service not reachable" (or "did not answer within 3 s"), for every payment: payment-service asks order-service what each checkout costs |
| Dashboard | The Order Service card fails (checkout, your checkouts, order lines, summary, reprint, Resilience4j checkbox), and Take payment fails as above. Inventory, Shipping, supplier feed and reconciliation still work. |
| Warehouse dock | No new packing slips |
| Checkout in progress when it stops | The checkout stays `PENDING`. Units already reserved in inventory-service are not released. A checkout accepted as `PENDING` by the fallback is finished when order-service is back. |
| **Not affected** | INV-01..INV-12, PAY-01, PAY-02, PAY-04, SHP-01..SHP-06, LG-01..03 |

### 9.3 Database path unavailable or saturated

This covers: `postgres` down, `pgbouncer` down, or PgBouncer's single server connection held by a
long-running transaction in any service (e.g. a stock reconciliation run).

| Affected | Effect |
|---|---|
| inventory-service | INV-01..INV-08 fail, after waiting up to 5 s for a connection. INV-10 is accepted (`202`), but the run fails or makes no progress. |
| order-service | ORD-01..ORD-09 fail. A checkout can fail at any step. If it fails after stock was reserved, the release calls fail too, because inventory-service also needs the database, and the checkout may stay `PENDING`. ORD-10 reports `DOWN`. |
| payment-service | PAY-01..PAY-03 fail, after waiting up to 5 s for a connection. PAY-04 reports `DOWN`. |
| shipping-service | SHP-01..SHP-03 fail, after waiting up to 5 s for a connection. SHP-04 reports `DOWN`. |
| Dashboard | Every list and action fails except reconciliation status and cancel, the Resilience4j checkboxes and the Customer traffic card |
| **Not affected** | INV-09, INV-11, INV-12, ORD-11..13, SHP-05, SHP-06, LG-01..03 (loadgenerator has no database; its customers' calls fail) |

Because all four shop services share one server connection, this failure always affects all of them
together, whichever service causes it, with or without Resilience4j: the circuit breakers guard only
the calls to inventory-service.

### 9.4 Docker Engine unavailable

Only ORD-11 is affected: `infrastructure` reports an error string. Nothing else uses the Docker
Engine.

### 9.5 Summary

| Dependency fails | inventory-service | order-service | payment-service | shipping-service | Dashboard |
|---|---|---|---|---|---|
| inventory-service stopped, Resilience4j off | Down | Checkout (ORD-05) fails fast, reprint (ORD-09) degrades; the rest works | Works; a payment for a failed checkout fails (`422`) | Shipments (SHP-03) fail fast; the rest works | Page cannot load |
| inventory-service hung, Resilience4j off | Down | Checkout waits for ever; then no request thread left, every endpoint stops answering | Payments fail: order-service does not answer | Shipments wait for ever; then no request thread left | Page cannot load |
| inventory-service hung, Resilience4j on | Down | Degraded: checkouts accepted as `PENDING` | Works | Degraded: shipments `QUEUED` | Page cannot load |
| order-service | Unaffected | Down | Payments (PAY-03) fail | Unaffected | Order Service card and Take payment fail |
| payment-service | Unaffected | Unaffected | Down | Unaffected | Take payment fails |
| shipping-service | Unaffected | Unaffected | Unaffected | Down | Shipping Service card fails |
| loadgenerator | Unaffected | Unaffected | Unaffected | Unaffected | Customer traffic card fails |
| PgBouncer / Postgres / held connection | All database endpoints fail | All database endpoints fail | All database endpoints fail | All database endpoints fail | Nearly all actions fail |
| Docker Engine | Unaffected | ORD-11 degraded | Unaffected | Unaffected | Unaffected |

### 9.6 payment-service, shipping-service or loadgenerator unavailable

No service depends on payment-service, shipping-service or loadgenerator: order-service does not call
them, and payment-service and shipping-service do not call each other. When one of them is down, only
its own endpoints (PAY-01..PAY-04, SHP-01..SHP-06 or LG-01..03) and its dashboard card fail, and, for
payment-service and shipping-service, the simulated customers' payments or shipments. Checkout, the
rest of the dashboard and inventory-service are not affected.

When order-service or shipping-service starts again, Resilience4j is back at `INVENTORY_RESILIENCE4J`
(default `false`), whatever it was switched to before; the remembered prices of order-service are lost.
When loadgenerator starts again, the customers stay stopped until Start customers is clicked (unless `TRAFFIC_AUTOSTART` is `true`; default `false`).

## 10. Change control

Breaking changes to the inventory-service endpoints that order-service calls must be released
together with order-service. Breaking changes to INV-02 must also be released together with
shipping-service, and breaking changes to ORD-07 together with payment-service.

| Change on inventory-service | Breaks in order-service, shipping-service |
|---|---|
| Path or parameters of INV-06 (`units`, `checkout`) | ORD-05 (every checkout) |
| Status codes of INV-06 (`404`, `409`) | ORD-05 error mapping: out-of-stock and unknown items would become `500` |
| Path or parameters of INV-07 | ORD-05 compensation: units would stay reserved after failed checkouts |
| Path of INV-02 | ORD-05 and ORD-09 packing slips (held). SHP-03: every request refused with `400` "There is no inventory item {id}", because the old path answers `404`. |
| Status code of INV-02 for an unknown item (`404`) | SHP-03 error mapping: unknown items would become `500` |
| Renaming or removing Item `id` | ORD-05: every checkout fails with `500` |
| Renaming or removing Item `name` or `unitPrice` | ORD-05: lines are recorded without a name, or priced at 0, without an error; checkouts accepted as `PENDING` priced at 0. SHP-03: pick lists say `null` instead of the item name, without an error. |
| Renaming or removing Item `bin` | ORD-05 and ORD-09: every slip held. SHP-03: every pick list line says `no bin`, without an error. |
| Adding Item fields | Nothing; unknown fields are ignored |

| Change on order-service | Breaks in payment-service |
|---|---|
| Path of ORD-07 | PAY-03: every payment refused with `400` "There is no checkout {id}", because the old path answers `404` |
| Renaming or removing Checkout `status`, `total` or `customer` | PAY-03: `status`: a failed checkout would be paid; `total`: every payment refused with `409`; `customer`: payments saved without a customer |
| Status value `FAILED` | PAY-03 would take payments for checkouts that were never placed |
| ORD-07 slower than 3 s | PAY-03 fails with `503` |

Changes to the endpoints the dashboard uses (INV-01, 03, 05, 08–11, ORD-01, 03–05, 07–09, 12, 13,
PAY-03, SHP-02, 03, 05, 06, LG-01..03) must be released together with
`inventory-service/src/main/resources/static/index.html`. The Order Service card relies on the ORD-05
`503` body carrying `checkout`, and on Checkout `status`, `total`, `failureReason`, `pendingReason`
and `basket` (sent on to SHP-03). The Shipping Service card relies on Shipment `status` and `pickList`.
Changes to ORD-05, PAY-03, SHP-03, INV-01 and INV-08 must also be released together with
`loadgenerator`, which relies on Checkout `id`, the ORD-05 `201`/`202`, PAY-03 `201`/`409`, and Item
`name`, `quantity`, `unitPrice`.

## 11. payment-service API

Common error body:

```json
{ "timestamp": "2026-12-01T10:15:30.123Z", "status": 400, "message": "Checkout 5 is already paid" }
```

Errors without a handler (for example a body that is not valid JSON, or a database failure) use
Spring Boot's default error body.

**Payment**:

| Field | Type | Notes |
|---|---|---|
| `id` | integer | Generated |
| `checkoutId` | integer | order-service checkout id, as sent. One payment per checkout. |
| `customer` | string | From the checkout (ORD-07) |
| `amount` | number | The checkout's `total`, from order-service. Never taken from the caller. |
| `orderStatus` | string | The checkout's `status` when it was paid: `CONFIRMED`, or `PENDING` (accepted while inventory-service was unavailable) |
| `capturedAt` | string (ISO-8601) | |

### PAY-01 Recent payments

`GET /api/payments` → `200` array of up to 20 Payments, newest first. Consumers: none in this repository.

### PAY-02 Get payment

`GET /api/payments/{id}` → `200` Payment, or `404` with an empty body. Consumers: none in this repository.

### PAY-03 Take a payment

`POST /api/payments`

Request:

```json
{ "checkoutId": 1583 }
```

| Field | Rule |
|---|---|
| `checkoutId` | Required. A checkout can be paid only once. |

payment-service asks order-service for the checkout (ORD-07: 1 s to connect, 3 s for the answer, no
retries) and charges its `total` to its `customer`. It pays `CONFIRMED` checkouts and `PENDING` ones
that are already priced (accepted while inventory-service was unavailable).

Response `201`, the Payment:

```json
{ "id": 1451, "checkoutId": 1583, "customer": "demo-customer", "amount": 32.39,
  "orderStatus": "CONFIRMED", "capturedAt": "2026-12-01T12:50:33.926Z" }
```

| Status | When | Payment record |
|---|---|---|
| `201` | Payment taken | Saved |
| `400` | No `checkoutId`; the checkout is already paid (`Checkout {id} is already paid`); or order-service answers `404` (`There is no checkout {id}`) | None |
| `409` | The checkout is not priced yet (`total` 0): "Checkout {id} is still being processed, pay it shortly" | None |
| `422` | The checkout is `FAILED`: "Payment failed: the order for checkout {id} could not be placed". Logged ERROR. | None |
| `503` | order-service did not answer within 3 s, or could not be reached: "Payment failed: order-service did not answer within 3 s. Please try again shortly." (or "...order-service not reachable..."). Logged ERROR with the stack trace. | None |
| `500` | Any other error, e.g. the database fails | None |

Downstream calls: ORD-07, once per payment. inventory-service is not called.

### PAY-04 Health

`GET /actuator/health` → `200` `{"status":"UP"}`, or `503` `{"status":"DOWN"}`. Includes the database,
not order-service: payment-service reports `UP` while every payment fails with `503` because
order-service does not answer.

## 12. shipping-service API

Common error body:

```json
{ "timestamp": "2026-12-01T10:15:30.123Z", "status": 400, "message": "Checkout 5 is already shipped" }
```

Errors without a handler use Spring Boot's default error body, as in §11.

**Shipment**:

| Field | Type | Notes |
|---|---|---|
| `id` | integer | Generated |
| `checkoutId` | integer | order-service checkout id, as sent. One shipment per checkout. Not checked with order-service. |
| `customer` | string | Trimmed |
| `address` | string | Delivery address, trimmed |
| `status` | string | `BOOKED`, or `QUEUED`: accepted while inventory-service was unavailable (Resilience4j on), booked later |
| `basket` | string | The lines as sent, `{itemId}x{quantity}` comma-separated, e.g. `5x1,7x2`; used to book a `QUEUED` shipment |
| `pickList` | string, nullable | One `{bin}: {quantity} x {item name}` per basket line, separated by `; `, with the names and bins inventory-service returns at booking time, e.g. `B-02: 1 x Wireless Mouse; C-01: 2 x USB-C Hub`. An item without a bin shows `no bin`. Null while `QUEUED`. |
| `bookedAt` | string (ISO-8601) | When it was accepted, then when it was booked |

### SHP-01 Recent shipments

`GET /api/shipments` → `200` array of up to 20 Shipments, newest first. Consumers: none in this repository.

### SHP-02 Get shipment

`GET /api/shipments/{id}` → `200` Shipment, or `404` with an empty body. Consumers: Dashboard
(Shipping Service card: your `QUEUED` shipments, every 5 s, until they are booked).

### SHP-03 Book a shipment

`POST /api/shipments`

Request:

```json
{ "checkoutId": 5, "customer": "acme-corp", "address": "1 Main Street",
  "lines": [ { "itemId": 5, "quantity": 1 }, { "itemId": 7, "quantity": 2 } ] }
```

| Field | Rule |
|---|---|
| `customer` | Required, not blank |
| `checkoutId` | Required. A checkout can be shipped only once. |
| `address` | Required, not blank |
| `lines` | At least one. Each needs an `itemId` and a `quantity` of at least 1. |

The dashboard sends one of the checkouts placed from the page (`id`, `customer`, and its `basket` as
lines) and the address typed in the card; loadgenerator sends the line it ordered. Each line's item is
looked up with INV-02, in order, before saving, plain or with Resilience4j (§8).

Response `201`, the Shipment:

```json
{ "id": 1447, "checkoutId": 1583, "customer": "demo-customer", "address": "12 Harbour Road",
  "status": "BOOKED", "basket": "5x1", "pickList": "B-02: 1 x Wireless Mouse",
  "bookedAt": "2026-12-01T12:50:34.112Z" }
```

| Status | When | Shipment record |
|---|---|---|
| `201` | Shipment booked | Saved, `BOOKED` |
| `202` | Resilience4j on and inventory-service unavailable (no answer in 2 s, not reachable, or breaker open): accepted, booked later by `bookQueued` | Saved, `QUEUED`, no pick list |
| `400` | Request invalid; the checkout is already shipped (`Checkout {id} is already shipped`); or inventory-service answers `404` for an item (`There is no inventory item {id}`) | None |
| `503` | Resilience4j off and inventory-service not reachable after retries: "The shipment could not be booked: inventory-service not reachable. Please try again shortly." | None |
| `500` | Any other error, e.g. inventory-service answers another `4xx` / `5xx`, or the database fails | None |

With Resilience4j off and inventory-service hung, the request never returns (§8).
Downstream calls: INV-02 for each line. order-service is not called.

### SHP-04 Health

`GET /actuator/health` → `200` `{"status":"UP"}`, or `503` `{"status":"DOWN"}`. Includes the database,
not inventory-service: shipping-service reports `UP` while every shipment fails with `503` because
inventory-service is down.

### SHP-05 Resilience4j setting

`GET /api/shipments/settings` → `200` `{ "resilience4j": false, "circuitBreaker": "CLOSED" }`, as
ORD-12. Consumers: Dashboard (Shipping Service card, checkbox and badge, every 5 s).

### SHP-06 Switch Resilience4j

`PUT /api/shipments/settings`, body `{ "resilience4j": true }`. As ORD-13: `200` Settings, `400`
`Send resilience4j: true or false` when the body has no `resilience4j`; in memory only, back to
`INVENTORY_RESILIENCE4J` (default `false`) when shipping-service restarts.
Consumers: Dashboard (Shipping Service card, checkbox).

## 13. loadgenerator API

loadgenerator plays the shop's other customers (§4.11), so that the services are under load as in
production. It starts only when Start customers is clicked (or with the service when `TRAFFIC_AUTOSTART` is `true`; default `false`); `TRAFFIC_SHOPPERS`
sets the number of shoppers (default 8). It has no database and logs only when it starts and stops.

**Row** (what the simulated customers saw for one call, over the last 60 s):

| Field | Type | Notes |
|---|---|---|
| `call` | string | `order-service: POST /api/checkout`, `payment-service: POST /api/payments`, `shipping-service: POST /api/shipments`, `inventory-service: supplier restock` |
| `requests` | integer | Calls made |
| `ok` | integer | `2xx` other than `202` |
| `fallback` | integer | `202`: accepted, finished later (`PENDING` checkout, `QUEUED` shipment) |
| `refused` | integer | `4xx` (e.g. out of stock, already paid) |
| `failed` | integer | `5xx`, no answer within 5 s, or no connection |
| `avgMillis` | integer | Average time per call |
| `lastFailure` | string, nullable | e.g. `HTTP 503: Payment failed: order-service did not answer within 3 s. Please try again shortly.`, `no answer within 5 s`, `could not connect: ConnectException` |

### LG-01 Traffic

`GET /api/traffic` → `200` `{ "running": true, "lastMinute": [ Row, ... ] }`, one Row per call above.
Served from memory. Consumers: Dashboard (Customer traffic card, every 3 s).

### LG-02 Start customers

`POST /api/traffic/start` → `200`, as LG-01. Does nothing if they are already running.
Consumers: Dashboard (Start customers).

### LG-03 Stop customers

`POST /api/traffic/stop` → `200`, as LG-01. Calls in progress are abandoned. Consumers: Dashboard
(Stop customers).

## 14. load-tester API

load-tester (port 8089) serves the load test page at `/` and the API below. It has no database; a test
and its results are held in memory until the next test or a restart. While a test runs it calls the
endpoints the test names on inventory-service, order-service, payment-service and shipping-service
(any of INV-01..INV-12, ORD-01..ORD-13, PAY-01..PAY-04, SHP-01..SHP-06 that a test lists; by default
INV-01, ORD-01, ORD-06, PAY-01, SHP-01). Nothing calls load-tester but its own page.

### LT-01 Configuration

`GET /api/load-test/config` → `200`
`{ "services": { "inventory-service": "http://inventory-service:8081", ... }, "maxThreads": 200,
"maxDurationMinutes": 60, "maxRequestsPerSecond": 2000, "maxTimeoutMs": 30000, "presets": [ Preset, ... ] }`.
A Preset is `{ service, method, path, body, writes, ticked, note }`.

### LT-02 Status

`GET /api/load-test` → `200`

| Field | Type | Notes |
|---|---|---|
| `state` | string | `IDLE` (no test since start-up), `RUNNING`, `FINISHED` (its time was up), `STOPPED` |
| `endedBecause` | string, nullable | e.g. `its time was up`, `it was stopped from the page` |
| `plan` | Plan, nullable | The test's settings, limits applied (see LT-03) |
| `startedAt`, `endsAt`, `finishedAt` | epoch ms, nullable | |
| `elapsedSeconds`, `remainingSeconds` | integer | |
| `activeThreads` | integer | Threads started and still sending |
| `requestsPerSecond` | number | Over the last 5 whole seconds; 0 when not running |
| `total` | Summary | Every endpoint together |
| `endpoints` | Summary[] | One per endpoint, labelled `service: METHOD path` |
| `chart` | Point[] | `{ second, requests, errors, avgMillis }` from the start, at most 300 points (several seconds averaged per point in a long test) |
| `recentErrors` | array | Last 20: `{ at, endpoint, message }`, e.g. `HTTP 503: ...`, `no answer within 10000 ms`, `could not connect: connection refused` |
| `tester` | object | The load tester's own `heapUsedMb`, `heapMaxMb`, `cpuPercent`, `liveThreads` |

Summary: `endpoint`, `requests`, `ok` (2xx/3xx), `clientErrors` (4xx), `serverErrors` (5xx), `timeouts`,
`connectionErrors`, `avgMillis`, `p50Millis`, `p95Millis`, `p99Millis` (upper bound of the latency
bucket), `maxMillis`.

### LT-03 Start a test

`POST /api/load-test/start`

```json
{ "threads": 50, "durationMinutes": 5, "rampUpSeconds": 30, "thinkTimeMs": 0, "requestsPerSecond": 0,
  "timeoutMs": 10000,
  "endpoints": [ { "service": "inventory-service", "method": "GET", "path": "/api/items", "weight": 2 },
                 { "service": "order-service", "method": "POST", "path": "/api/checkout", "weight": 1,
                   "body": "{\"customer\":\"{{customer}}\",\"lines\":[{\"itemId\":{{rand:1-10}},\"quantity\":1}]}" } ] }
```

→ `200`, as LT-02. `requestsPerSecond` 0 takes the server ceiling; `timeoutMs` 0 takes 10000; `weight` 0
takes 1. `400` `{ "message": ... }` when a value is outside its limit (threads 1..`maxThreads`, duration
over 0 and up to `maxDurationMinutes`, ramp-up shorter than the test, think time 0..60000, timeout
100..`maxTimeoutMs`, 1..20 endpoints, a known service, `GET`/`POST`/`PUT`/`DELETE`, a path starting
with `/` that stays on the service, body up to 10000 characters, weight 1..100). `409` when a test is
already running.

### LT-04 Stop

`POST /api/load-test/stop` → `200`, as LT-02 with `state` `STOPPED`. Requests in flight are abandoned
and not counted. Does nothing when no test is running.
