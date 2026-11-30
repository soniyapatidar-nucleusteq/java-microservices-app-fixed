# Architecture Overview

| | |
|---|---|
| **System** | Java Microservices App (shop): inventory, checkout and orders |
| **Applies to** | `inventory-service` 0.0.1-SNAPSHOT, `order-service` 0.0.1-SNAPSHOT, branch `main` |
| **Status** | Current |
| **Last reviewed** | 2026-12-01 |
| **Related** | [API contracts and service dependencies](API_CONTRACTS.md) · [Incident runbook](RUNBOOK.md) · [README](../README.md) · [Log scenarios](../LOG_SCENARIOS.md) |

### Revision history

| Version | Date | Change |
|---|---|---|
| 1.0 | 2026-12-01 | First version, written from the code on `main` |

---

## 1. Purpose and scope

This document describes how the shop system is built and deployed: its services, how they talk to
each other, where data lives, and the constraints that shape it. It is for engineers who change the
code, for on-call engineers, and for anyone assessing the impact of a change or an outage.

The interface-level detail (every endpoint, its payloads, its callers, and the dependency map) is
in [API_CONTRACTS.md](API_CONTRACTS.md). This document links to it instead of repeating it.

**In scope:** `inventory-service`, `order-service`, `pgbouncer`, `postgres`, and the operations
dashboard served by `inventory-service`.
**Out of scope:** `synthetic_kpi/`, a fixture generator unrelated to the running system.

## 2. System context

The system lets store operations staff keep the catalogue and stock, take customer checkouts, apply
supplier restock deliveries, and reconcile shelf stock against the stock ledger. All of this is done
from one browser dashboard.

```mermaid
flowchart LR
    op([Operator<br/>browser dashboard])
    people([Warehouse dock, buyers,<br/>stock team, supplier managers<br/>read the service consoles])

    subgraph net[Docker network: app-network]
        inv[inventory-service<br/>:8081]
        ord[order-service<br/>:8082]
        pgb[pgbouncer<br/>:6432]
        pg[(postgres<br/>database: shop)]
    end

    dk[[Docker Engine API<br/>/var/run/docker.sock]]

    op -- "GET / (dashboard page)<br/>/api/items, /api/supplier-feed,<br/>/api/reconciliation" --> inv
    op -- "/api/orders, /api/checkout" --> ord
    ord -- "reserve / release stock,<br/>item look-up (HTTP/JSON)" --> inv
    inv -- "JDBC" --> pgb
    ord -- "JDBC" --> pgb
    pgb -- "one server connection" --> pg
    ord -- "container stats" --> dk
    inv -. "stdout" .-> people
    ord -. "stdout" .-> people
```

| Actor / system | Interaction |
|---|---|
| Operator (browser) | Loads the dashboard from `inventory-service` (`GET /`) and calls both services' REST APIs directly from the page |
| Warehouse dock | Reads packing slips that `order-service` prints to its console |
| Buyers | Read low-stock notices that `inventory-service` prints to its console |
| Stock team | Follows reconciliation progress on the `inventory-service` console |
| Supplier account managers | Read the supplier feed reject report on the `inventory-service` console |
| Docker Engine | Queried by `order-service` for its own container's CPU and memory figures |

There is no API gateway or reverse proxy. The browser calls `inventory-service` on port 8081 and
`order-service` on port 8082 of the same host, and every controller allows any origin (CORS `*`).

## 3. Building blocks

### 3.1 inventory-service

The system of record for catalogue items: name, shelf quantity, unit price and warehouse bin. It
keeps the stock ledger, holds and returns stock for checkouts, applies supplier restock feeds, runs
stock reconciliation, and serves the operations dashboard.

Package `com.example.inventory`.

| Component | Kind | Responsibility |
|---|---|---|
| `InventoryApplication` | Application entry point, REST controller | Item maintenance on `/api/items`. On an empty database it seeds 10 items, each with an "opening stock" ledger movement. |
| `StockController` | REST controller | `/api/stock/{id}/reserve` and `/api/stock/{id}/release`, called by `order-service` checkout |
| `StockService` | Service | Reserves and releases stock. Each change is one transaction, so two checkouts cannot both take the last units, and each change is written to the ledger. Prints a low-stock notice when an item drops under 5 units. |
| `SupplierFeedController` | REST controller | `/api/supplier-feed`: the supplier's feed text is the request body |
| `SupplierFeedImporter` | Service | Applies a restock feed in one transaction: adds delivered units, sets the supplier's price, creates unknown products. Writes rejected rows to the reject report on stdout. |
| `ReconciliationController` | REST controller | `/api/reconciliation`: start, follow and cancel a run |
| `StockReconciliation` | Service | Checks each item's shelf count against its ledger total on a pool of 4 worker threads. One run at a time; progress goes to stdout. |
| `ItemRepository`, `StockMovementRepository` | Spring Data JPA | Tables `item` and `stock_movement` |
| `TelemetryAspect` | AOP aspect | Reports a span for every public call on controllers, services and components, except the reconciliation status poll |
| `static/index.html` | Static page | The operations dashboard |

### 3.2 order-service

Owns customer checkout and orders: pricing, the finance audit trail, the order trace, and packing
slips for the warehouse. It has no stock of its own. Every checkout reserves stock through
`inventory-service`'s API.

Packages `com.example.order` and `com.example.order.checkout`.

| Component | Kind | Responsibility |
|---|---|---|
| `OrderApplication` | Application entry point, REST controller | Direct orders on `/api/orders` (single order lines entered by hand). On an empty database it seeds 10 orders. |
| `CheckoutController` | REST controller | `/api/checkout` endpoints. Maps checkout failures to HTTP status codes. |
| `CheckoutWorkflow` | Service | Runs a checkout step by step (reserve-stock → price → record-orders → confirm). If a step fails, it releases the stock already reserved and marks the checkout failed. |
| `InventoryClient` | Component (HTTP client) | Calls `inventory-service`'s stock and item API, with timeouts and retries (see §7.4) |
| `PricingEngine` | Component | Applies the price list rules: volume discount, coupon, 8 % tax, rounded to the cent |
| `InvoiceCheck` | Component | Finance's independent check: works the invoice total out again line by line and compares it with the amount charged |
| `CheckoutAudit` | Component | The `order-audit` stream: what was sold, to whom, and for how much |
| `WorkflowTrace` | Component | The `order-trace` stream: one line per order or checkout step |
| `PackingSlipPrinter` | Component | Prints the packing slip on the console for the dock. Looks up each item's bin in `inventory-service` at print time. A slip that cannot be completed is held, not half printed. |
| `CustomerSummary` | Service | Per-customer totals: checkouts, confirmed checkouts, units, amount spent, average basket |
| `UnifiedMetricsEndpoint` | Actuator endpoint | `/actuator/unified-metrics`: JVM figures from Micrometer plus container figures from the Docker Engine |
| `OrderRepository`, `CheckoutRepository` | Spring Data JPA | Tables `product_order` and `checkouts` |
| `TelemetryAspect` | AOP aspect | Reports a span for every public call on controllers, services and components, except `WorkflowTrace` and the metrics endpoint |

### 3.3 pgbouncer

A connection pooler in front of Postgres, built from `pgbouncer/` (Alpine 3.20 + `pgbouncer`). It
holds the system's only connection to Postgres and lends it to one transaction at a time.
See §5.2.

### 3.4 postgres

PostgreSQL 16 (`postgres:16-alpine`), database `shop`. It is shared by both services, and each
service keeps its own tables. It reaches no service directly and is reached only through
`pgbouncer`.

## 4. Deployment view

The system is deployed with `docker compose` (`docker-compose.yml`). All containers are on the
bridge network `app-network`.

| Container | Built from / image | Host port | Starts after | Notes |
|---|---|---|---|---|
| `postgres` | `postgres:16-alpine` | none (5432 internal) | n/a | No volume: `docker compose down` discards all data. Health check: `pg_isready`. |
| `pgbouncer` | `pgbouncer/Dockerfile` | none (6432 internal) | `postgres` healthy | Transaction pooling, one server connection |
| `inventory-service` | `inventory-service/Dockerfile` | 8081 | `pgbouncer` started | Also serves the dashboard at `/` |
| `order-service` | `order-service/Dockerfile` | 8082 | `pgbouncer`, `inventory-service` started | `INVENTORY_BASE_URL=http://inventory-service:8081`; mounts `/var/run/docker.sock` |

Both service images are built in two stages: Maven 3.9.6 on Eclipse Temurin 21 builds the jar, and
an Eclipse Temurin 21 JRE runs it. `depends_on` only orders start-up. It does not wait for a
service to be ready, and nothing restarts a service that stops.

### 4.1 Technology stack

| Concern | Choice |
|---|---|
| Language / runtime | Java 17 language level, run on Temurin 21 |
| Framework | Spring Boot 3.2.4 (web, data-jpa, aop; actuator in `order-service` only) |
| Persistence | Hibernate via Spring Data JPA; schema maintained by `spring.jpa.hibernate.ddl-auto=update` at start-up (no migration tool) |
| Connection pooling | HikariCP in each service (`inventory-pool`, `order-pool`, 10 connections each, 5 s acquire timeout), then PgBouncer |
| Service-to-service HTTP | Spring `RestClient` (`InventoryClient`) |
| Telemetry | Acme telemetry SDK 2.3.1, vendored under each service's `libs/` |
| Container metrics | docker-java 3.3.4 (`order-service`) |
| Dashboard | Static HTML and JavaScript served by `inventory-service` |

### 4.2 Configuration

| Variable | Service | Default | Purpose |
|---|---|---|---|
| `SERVER_PORT` | both | 8081 / 8082 | HTTP port |
| `SPRING_DATASOURCE_URL` | both | `jdbc:postgresql://pgbouncer:6432/shop?prepareThreshold=0` | Database, through PgBouncer |
| `SPRING_DATASOURCE_USERNAME` / `_PASSWORD` | both | `shop` / `shop` | Database credentials |
| `INVENTORY_BASE_URL` | order-service | `http://localhost:8081` (compose: `http://inventory-service:8081`) | Base URL of `inventory-service` for `InventoryClient` |

`prepareThreshold=0` turns off server-side prepared statements. PgBouncer's transaction pooling
requires this.

## 5. Data architecture

### 5.1 Ownership

There is one database (`shop`), and each table has exactly one owning service. No service reads or
writes another service's tables. Data crosses the service boundary only through the HTTP API, and
there are no foreign keys between the two services' tables.

| Table | Owner | Contents |
|---|---|---|
| `item` | inventory-service | `id`, `name`, `quantity` (on the shelf), `unit_price`, `bin` (warehouse location, e.g. `A-03`) |
| `stock_movement` | inventory-service | The stock ledger: `id`, `item_id`, `delta` (+/- units), `reason`, `at` |
| `checkouts` | order-service | `id`, `customer`, `coupon_code`, `status` (`PENDING` / `CONFIRMED` / `FAILED`), `units`, `subtotal`, `volume_discount`, `coupon_discount`, `tax`, `total`, `failure_reason`, `created_at` |
| `product_order` | order-service | Order lines: `id`, `product_name`, `price`, `quantity`, `checkout_id` (null for direct orders), `item_id` (inventory item, by id) |

**Stock ledger rule.** An item's shelf `quantity` should equal the sum of its `stock_movement.delta`
values. Every stock change made through the API writes a movement, and each movement's `reason` says
where it came from:

| Reason | Written by |
|---|---|
| `opening stock` | Seeding, and `POST /api/items` |
| `reserved for checkout {id}` (negative) | `StockService.reserve` |
| `released from checkout {id}` (positive) | `StockService.release` |
| `delivered by {supplier}` (positive) | `SupplierFeedImporter.importFeed` |

`PUT /api/items/{id}` sets the quantity directly and writes no movement. This is how a manual
correction is made, and reconciliation reports it as a difference.

### 5.2 Connection path and the single database connection

```
inventory-service ─ Hikari "inventory-pool" (10) ─┐
                                                  ├─► PgBouncer :6432 ─► 1 server connection ─► Postgres :5432
order-service ───── Hikari "order-pool" (10) ─────┘    (transaction pooling)
```

| PgBouncer setting | Value | Effect |
|---|---|---|
| `pool_mode` | `transaction` | A client holds the server connection only while its transaction runs |
| `default_pool_size` / `max_db_connections` | 1 / 1 | One connection to Postgres for the whole system |
| `max_client_conn` | 200 | Client sessions PgBouncer accepts (both Hikari pools together use at most 20) |
| `query_wait_timeout` | 5 s | A query that waits longer than this for the connection is refused |

**Consequence:** at any moment, at most one transaction from either service runs against Postgres.
All database work in both services is serialised through that one connection. A transaction that
stays open delays every other database call in **both** services, and calls that wait more than 5 s
are refused. Stock reconciliation keeps one read-only transaction open for its whole run (see §6.5).

## 6. Key flows

The call chains below are summaries. The per-endpoint lineage is in
[API_CONTRACTS.md §4](API_CONTRACTS.md#4-call-chains-by-business-flow).

### 6.1 Checkout

```mermaid
sequenceDiagram
    autonumber
    actor Op as Dashboard (browser)
    participant CC as CheckoutController
    participant WF as CheckoutWorkflow
    participant IC as InventoryClient
    participant INV as inventory-service
    participant DB as PgBouncer / Postgres

    Op->>CC: POST /api/checkout
    CC->>WF: run(request)
    WF->>WF: validate basket
    WF->>DB: insert checkouts (PENDING)
    loop each basket line (step reserve-stock)
        WF->>IC: reserve(itemId, units, checkoutId)
        IC->>INV: POST /api/stock/{id}/reserve?units&checkout
        INV->>DB: update item.quantity, insert stock_movement (-units)
        INV-->>IC: 200 Item {id, name, quantity, unitPrice, bin}
    end
    WF->>WF: PricingEngine.quote (step price)
    WF->>DB: insert product_order per line (step record-orders)
    WF->>DB: update checkouts to CONFIRMED (step confirm)
    WF->>WF: CheckoutAudit.confirmed, InvoiceCheck
    loop each order line (PackingSlipPrinter.print)
        WF->>IC: getItem(itemId)
        IC->>INV: GET /api/items/{id}
        INV-->>IC: 200 Item (bin)
    end
    WF-->>CC: Checkout (CONFIRMED)
    CC-->>Op: 201 Checkout
```

- Stock is reserved one line at a time, in basket order. Each reservation is its own transaction in
  `inventory-service`.
- The prices used are the unit prices `inventory-service` returns from the reservation. `order-service`
  keeps no price list of its own.
- Each `order-service` write is its own transaction. `CheckoutWorkflow.run` is not wrapped in one.
- After confirmation, the invoice check and the packing slip do not change the result. An invoice
  mismatch is a WARN on `order-audit`, and a slip that cannot be completed is held.

### 6.2 Checkout failure and compensation

If a step fails after stock has been reserved, `CheckoutWorkflow.fail` calls
`POST /api/stock/{id}/release` for each line already held, then marks the checkout `FAILED` with a
reason (`out of stock`, `invalid basket`, `inventory unavailable`, `internal error`) and writes it to
`order-audit`. If a release call fails, the error is logged with the units to return by hand
("release them by hand"). The checkout is still marked failed.

There is no distributed transaction between the two services. Cross-service consistency rests on
this compensation, which only runs while `order-service` itself is running (§8).

### 6.3 Packing slip and reprint

When a checkout is confirmed, `PackingSlipPrinter.print` writes the slip to the console: one header
line, one "pick" line per order line with the item's current bin, and the dock it ships from
(`dock-1` to `dock-3`, by checkout id). The bin is read from `inventory-service`
(`GET /api/items/{id}`) when the slip is printed, because items move. **Reprint slip**
(`POST /api/checkout/{id}/slip`) prints a confirmed checkout's slip again from its stored order lines.

### 6.4 Supplier restock feed

`POST /api/supplier-feed?supplier=...` with a `text/plain` body of `name;quantity;unitPrice` rows. An
optional header row gives the column order. The feed is applied in one transaction. A known product
(matched by name, ignoring case) gets the delivered units added and the new price. An unknown product
is created. Each applied row writes a `delivered by {supplier}` ledger movement. Rows that cannot be
applied are written to the reject report on stdout and returned in the response.

### 6.5 Stock reconciliation

`POST /api/reconciliation/start` returns at once (202) and starts a run on a background thread
(`reconcile-{run}`). The run reads all items once, inside one read-only transaction, so every check
compares against the same snapshot. It then checks each item's ledger total
(`StockMovementRepository.ledgerStock`) on 4 worker threads. Items whose check fails are checked
again in the next pass until all are checked. The dashboard polls `GET /api/reconciliation` every
2 s. `POST /api/reconciliation/cancel` stops the workers and interrupts the run. Only one run can be
in progress.

Because the run's read-only transaction stays open for the whole run, the run holds the system's
single database connection for as long as it lasts (§5.2).

### 6.6 Direct orders

`POST /api/orders` records a single order line as entered (product name and price). `DELETE
/api/orders/{id}` removes one. Neither calls `inventory-service`, so direct orders do not reserve or
release stock. Each writes an `order-trace` line.

## 7. Cross-cutting concerns

### 7.1 Logging

Both services log to the console only. Log collection is left to the container runtime.

| Stream | Written by | Notes |
|---|---|---|
| Class loggers | Application classes | Standard Spring Boot layout, with source file and line |
| `order-trace` | `WorkflowTrace` (order-service) | One line per checkout step or direct order, tagged with where it was recorded |
| `order-audit` | `CheckoutAudit` (order-service) | Finance audit trail: confirmed, cancelled, invoice check failed |
| Console prints | `PackingSlipPrinter`, `StockService`, `SupplierFeedImporter`, `StockReconciliation` | Plain text for the dock, buyers, supplier managers and stock team. Errors start with `ERROR`. |

[LOG_SCENARIOS.md](../LOG_SCENARIOS.md) lists the lines each feature produces.

### 7.2 Telemetry

`TelemetryAspect` in each service wraps public methods of controllers, services and components and
reports one span per call (`Class.method`, duration) to the Acme telemetry SDK. The SDK buffers
spans and exports them in batches of 5. In this deployment the exporter reports each batch to the
console. No collector endpoint is configured.

### 7.3 Health and metrics

| Service | Endpoint | Content |
|---|---|---|
| order-service | `/actuator/health` | Spring Boot health (includes the database) |
| order-service | `/actuator/unified-metrics` | JVM memory and threads, plus container CPU and memory from the Docker Engine |
| inventory-service | none | Actuator is not included |

### 7.4 Service-to-service resilience

`InventoryClient` (order-service → inventory-service):

| Setting | Value |
|---|---|
| Connect timeout | 1 s |
| Read timeout | 3 s |
| Retries | Up to 3 attempts, only when the service cannot be reached (connection refused, unknown host, timeout) |
| Pause between attempts | 250 ms × attempt number |
| Not retried | Any HTTP response, including 404 and 409 |

When all attempts fail, `InventoryUnavailableException` is raised and checkout answers 503. The full
status mapping is in [API_CONTRACTS.md §8](API_CONTRACTS.md#8-error-handling-between-services).

### 7.5 Error responses

Each controller maps its own exceptions to a JSON body with `timestamp`, `status` and `message`
(`inventory-service` adds `error`). Exceptions without a handler fall back to Spring Boot's default
error response.

### 7.6 Security

- No endpoint requires authentication or authorisation.
- CORS allows every origin on every controller.
- Database credentials are plain-text defaults in `application.properties` and `pgbouncer/userlist.txt`.
- `order-service` mounts the Docker socket, which gives the container full control of the Docker Engine.

The system is meant for internal and test environments in this form.

## 8. Constraints and known limitations

| # | Constraint / limitation | Impact |
|---|---|---|
| C1 | **One database connection for the whole system** (PgBouncer, pool size 1, transaction pooling) | All database work in both services is serialised. A long or stuck transaction in either service blocks the other service's database calls, which are refused after 5 s. Stock reconciliation holds a transaction for its whole run. |
| C2 | **Checkout is not atomic across services** | If `order-service` stops in the middle of a checkout, the checkout stays `PENDING` and the stock already reserved is not released. The ledger then shows `reserved for checkout {id}` with no matching release. |
| C3 | **Failed releases need a person** | If `inventory-service` cannot be reached while a failed checkout is being compensated, the units stay reserved. The error log names them. |
| C4 | **`order-service` depends on `inventory-service` being up** | Checkout and packing slips need `inventory-service`. Direct orders, order lists and checkout history do not (see [API_CONTRACTS.md §9](API_CONTRACTS.md#9-failure-impact-by-dependency)). |
| C5 | **The dashboard is served by `inventory-service`** | If `inventory-service` is down, the dashboard cannot be loaded, including its order and checkout cards, even though `order-service` is up. |
| C6 | **Direct orders do not touch stock** | `POST /api/orders` and `DELETE /api/orders/{id}` record and remove order lines only. Stock is reserved only by checkout. |
| C7 | **Copied item data is not updated** | A checkout copies the item's name and price into `product_order` when the stock is reserved. Later renames or price changes in `inventory-service` do not change existing orders. |
| C8 | **No persistence across restarts of the stack** | `postgres` has no volume. `docker compose down` discards all data, and the services re-seed on next start. |
| C9 | **Schema changes are applied by Hibernate at start-up** | `ddl-auto=update` adds tables and columns but never drops or renames them. There is no versioned migration. |

## 9. Related documents

- [API_CONTRACTS.md](API_CONTRACTS.md): every endpoint's contract, its consumers, the service
  dependency map, data lineage, and the failure impact of each dependency.
- [RUNBOOK.md](RUNBOOK.md): the incidents seen in production-like runs, and how to recover from each.
- [README.md](../README.md): how to run the system.
- [LOG_SCENARIOS.md](../LOG_SCENARIOS.md): the log lines each feature writes.
