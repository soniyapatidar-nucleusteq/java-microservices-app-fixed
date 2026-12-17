# Architecture Overview

| | |
|---|---|
| **System** | Java Microservices App (shop): inventory, checkout and orders |
| **Applies to** | `inventory-service` 0.0.1-SNAPSHOT, `order-service` 0.0.1-SNAPSHOT, `payment-service` 0.0.1-SNAPSHOT, `shipping-service` 0.0.1-SNAPSHOT, `loadgenerator` 0.0.1-SNAPSHOT, `load-tester` 0.0.1-SNAPSHOT, branch `main` |
| **Status** | Current |
| **Last reviewed** | 2026-12-17 |
| **Related** | [API contracts and service dependencies](API_CONTRACTS.md) · [Incident runbook](RUNBOOK.md) · [README](../README.md) · [Log scenarios](../LOG_SCENARIOS.md) |

### Revision history

| Version | Date | Change |
|---|---|---|
| 1.0 | 2026-12-01 | First version, written from the code on `main` |
| 1.1 | 2026-12-01 | Added `payment-service`, `shipping-service` and `loadgenerator`; Resilience4j option, PENDING / QUEUED fallback and stuck-thread detection in `order-service` and `shipping-service` |
| 1.2 | 2026-12-17 | Added `load-tester` (§3.8); CPU and memory limits, heap cap and `restart: unless-stopped` for the Java services (§4) |

---

## 1. Purpose and scope

This document describes how the shop system is built and deployed: its services, how they talk to
each other, where data lives, and the constraints that shape it. It is for engineers who change the
code, for on-call engineers, and for anyone assessing the impact of a change or an outage.

The interface-level detail (every endpoint, its payloads, its callers, and the dependency map) is
in [API_CONTRACTS.md](API_CONTRACTS.md). This document links to it instead of repeating it.

**In scope:** `inventory-service`, `order-service`, `payment-service`, `shipping-service`,
`loadgenerator`, `pgbouncer`, `postgres`, and the operations dashboard served by `inventory-service`.
**Out of scope:** `synthetic_kpi/`, a fixture generator unrelated to the running system.

`payment-service`, `shipping-service` and `loadgenerator` exist so that an `inventory-service` outage
can be recreated under steady customer traffic, with and without Resilience4j on the calls to
`inventory-service`. They are used by scenario 9 in
[LOG_SCENARIOS.md](../LOG_SCENARIOS.md#9-inventory-service-goes-down-three-cases), which is run from
the dashboard.

## 2. System context

The system lets store operations staff keep the catalogue and stock, take customer checkouts, apply
supplier restock deliveries, and reconcile shelf stock against the stock ledger. All of this is done
from one browser dashboard.

From the same dashboard, staff take the payment for a checkout and book its shipment, through
`payment-service` and `shipping-service` (§3.5, §3.6), and start or stop the simulated customer
traffic of `loadgenerator` (§3.7).

```mermaid
flowchart LR
    op([Operator<br/>browser dashboard])
    people([Warehouse dock, buyers,<br/>stock team, supplier managers<br/>read the service consoles])

    subgraph net[Docker network: app-network]
        inv[inventory-service<br/>:8081]
        ord[order-service<br/>:8082]
        pay[payment-service<br/>:8083]
        shp[shipping-service<br/>:8084]
        lg[loadgenerator<br/>:8085]
        pgb[pgbouncer<br/>:6432]
        pg[(postgres<br/>database: shop)]
    end

    dk[[Docker Engine API<br/>/var/run/docker.sock]]

    op -- "GET / (dashboard page)<br/>/api/items, /api/supplier-feed,<br/>/api/reconciliation" --> inv
    op -- "/api/orders, /api/checkout" --> ord
    op -- "/api/payments" --> pay
    op -- "/api/shipments" --> shp
    op -- "/api/traffic" --> lg
    ord -- "reserve / release stock,<br/>item look-up (HTTP/JSON)" --> inv
    pay -- "checkout look-up (HTTP/JSON)" --> ord
    shp -- "item look-up (HTTP/JSON)" --> inv
    lg -- "simulated customers:<br/>checkout" --> ord
    lg -- "payment" --> pay
    lg -- "shipment" --> shp
    lg -- "stock check, restock" --> inv
    inv -- "JDBC" --> pgb
    ord -- "JDBC" --> pgb
    pay -- "JDBC" --> pgb
    shp -- "JDBC" --> pgb
    pgb -- "one server connection" --> pg
    ord -- "container stats" --> dk
    inv -. "stdout" .-> people
    ord -. "stdout" .-> people
```

| Actor / system | Interaction |
|---|---|
| Operator (browser) | Loads the dashboard from `inventory-service` (`GET /`) and calls the REST APIs of the four shop services and of `loadgenerator` directly from the page |
| Warehouse dock | Reads packing slips that `order-service` prints to its console |
| Buyers | Read low-stock notices that `inventory-service` prints to its console |
| Stock team | Follows reconciliation progress on the `inventory-service` console |
| Supplier account managers | Read the supplier feed reject report on the `inventory-service` console |
| Docker Engine | Queried by `order-service` for its own container's CPU and memory figures |

There is no API gateway or reverse proxy. The browser calls `inventory-service` on port 8081 and
`order-service` on port 8082 of the same host, and every controller allows any origin (CORS `*`).
The page calls `payment-service` on port 8083, `shipping-service` on port 8084 and `loadgenerator`
on port 8085 the same way.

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
`inventory-service`'s API. Those calls can go through Resilience4j, switched while the service runs
(§7.4); with it on, a checkout that cannot reach `inventory-service` is accepted as `PENDING` and
finished later. `payment-service` asks it about every checkout it is paid for.

Packages `com.example.order` and `com.example.order.checkout`.

| Component | Kind | Responsibility |
|---|---|---|
| `OrderApplication` | Application entry point, REST controller | Direct orders on `/api/orders` (single order lines entered by hand). On an empty database it seeds 10 orders. |
| `CheckoutController` | REST controller | `/api/checkout` endpoints, including `/api/checkout/settings` (Resilience4j on or off, circuit breaker state). Maps checkout failures to HTTP status codes; answers 202 for a checkout accepted as `PENDING`. |
| `CheckoutWorkflow` | Service | Runs a checkout step by step (reserve-stock → price → record-orders → confirm). If a step fails, it releases the stock already reserved and marks the checkout failed. With Resilience4j on and `inventory-service` unavailable, it holds the checkout instead: `PENDING`, priced from the items' last known prices. |
| `InventoryClient` | Component (HTTP client) | Calls `inventory-service`'s stock and item API, as plain HTTP with no read timeout or through Resilience4j with a 2 s timeout and the circuit breaker `inventory` (see §7.4). Remembers every item it gets back, with its price, for the `PENDING` fallback. |
| `PendingCheckouts` | Scheduled component | Every 10 s, finishes the `PENDING` checkouts oldest first (reserve, price, record, confirm). Waits while the circuit breaker is open. Scheduling is enabled by `SchedulingConfig`. |
| `StuckRequestDetection` | Configuration | Adds Tomcat's `StuckThreadDetectionValve` (10 s threshold) to the service's 16 request threads |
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

PostgreSQL 16 (`postgres:16-alpine`), database `shop`. It is shared by the four shop services, and each
service keeps its own tables. It reaches no service directly and is reached only through
`pgbouncer`.

### 3.5 payment-service

Takes the payment for a checkout and keeps a record of it, one payment per checkout. The caller sends
only the checkout id: for every payment, `payment-service` asks `order-service` what the checkout
costs, who it is for and how it stands (`GET /api/checkout/{id}`), and never takes the amount from the
caller. It pays a `CONFIRMED` checkout, or a `PENDING` one that has already been priced (§6.7). It does
not call `inventory-service`, so it keeps working while `inventory-service` is down, as long as
`order-service` answers. The dashboard's Payment Service card and `loadgenerator`'s payers call it;
no other service does.

Package `com.example.payment`.

| Component | Kind | Responsibility |
|---|---|---|
| `PaymentApplication` | Application entry point | Starts the service. Seeds no data. |
| `PaymentController` | REST controller | `/api/payments`: take a payment, list the 20 most recent, get one. Maps `InvalidPaymentException` to 400, `CheckoutNotReadyException` to 409, `OrderNotPlacedException` to 422 and `OrderUnavailableException` to 503. |
| `PaymentService` | Service | Refuses a second payment for the same checkout, looks the checkout up in `order-service`, refuses a `FAILED` one ("the order could not be placed") and one not priced yet, and saves the payment with the amount, customer and order status `order-service` returned |
| `OrderClient` | Component (HTTP client) | Calls `order-service`'s `GET /api/checkout/{id}`: 1 s connect timeout, 3 s read timeout, no retries, no circuit breaker (§7.4) |
| `PaymentRepository` | Spring Data JPA | Table `payment` |

Unlike `inventory-service` and `order-service`, it has no aspect and no jar under `libs/` (§7.2). It
keeps Tomcat's default request threads and has no stuck-thread detection.

### 3.6 shipping-service

Books the delivery of a checkout, one shipment per checkout: the delivery address and a pick list of
what to pick from which warehouse bin. The caller sends the checkout id, customer, address and basket
lines; they are not checked with `order-service`. Every shipment looks each line's item up in
`inventory-service` (`GET /api/items/{id}`, one call per line) for the item's name and bin. The
dashboard's Shipping Service card and `loadgenerator`'s warehouse workers call it; no other service
does.

Its calls to `inventory-service` work like `order-service`'s (§7.4): plain HTTP with no read timeout,
or Resilience4j with a 2 s timeout and its own circuit breaker `inventory`, switched while the service
runs. With Resilience4j on and `inventory-service` unavailable, a shipment is not refused: it is saved
as `QUEUED` (no pick list yet) and booked later.

Package `com.example.shipping`.

| Component | Kind | Responsibility |
|---|---|---|
| `ShippingApplication` | Application entry point | Starts the service and enables scheduling. Seeds no data. |
| `ShipmentController` | REST controller | `/api/shipments`: book a shipment, list the 20 most recent, get one. `/api/shipments/settings`: Resilience4j on or off, circuit breaker state. Answers 201 for a booked shipment and 202 for a `QUEUED` one. Maps `InvalidShipmentException` to 400 and `InventoryUnavailableException` to 503. |
| `ShippingService` | Service | Refuses a second shipment for the same checkout, looks each line's item up, and saves the shipment `BOOKED` with its pick list (`B-02: 1 x Wireless Mouse; C-01: 2 x USB-C Hub`, `no bin` for an item without one). Keeps the basket (`5x1,7x2`) so that a `QUEUED` shipment can be booked later. Every 10 s (`bookQueued`) it books the `QUEUED` shipments oldest first, unless the circuit breaker is open. |
| `InventoryClient` | Component (HTTP client) | Calls `inventory-service`'s item API (`getItem`), in the same two modes and with the same settings as `order-service`'s (§7.4) |
| `StuckRequestDetection` | Configuration | Adds Tomcat's `StuckThreadDetectionValve` (10 s threshold) to the service's 16 request threads |
| `ShipmentRepository` | Spring Data JPA | Table `shipment` |

Like `payment-service`, it has no aspect and no jar under `libs/` (§7.2).

### 3.7 loadgenerator

Plays the shop's other customers all the time, so that an outage meets concurrent traffic. It is a
Spring Boot web application with no database, built from `loadgenerator/`. Package
`com.example.loadgen`.

| Simulated customer | How many | What it does |
|---|---|---|
| Shopper | 8 (`TRAFFIC_SHOPPERS`) | `POST /api/checkout` on `order-service` for one item (1–2 units), then thinks 3–6 s |
| Payer | 3 | `POST /api/payments` on `payment-service` for each accepted checkout (201 or 202), 10–30 s after it was placed. On a 409 or a failure, tries again 2–5 s later, up to 20 attempts. |
| Warehouse worker | 3 | `POST /api/shipments` on `shipping-service` 5–15 s after each payment. On a failure, tries again 2–5 s later, up to 20 attempts. |
| Supplier | 1 | Every 10 s, `GET /api/items` on `inventory-service`, then restocks every item below 25 units with 40 more (`POST /api/supplier-feed?supplier=acme-wholesale`) |

Every call gives up after 5 s. `TrafficStats` counts what the customers saw over the last 60 s, per
call: OK, fallback (202), refused (4xx) and failed (5xx, time-out, no connection), with the average
time and the last failure. `TrafficController` serves it on `/api/traffic`, with `/api/traffic/start`
and `/api/traffic/stop`; the dashboard's Customer traffic card shows it every 3 s. Traffic starts only when
**Start customers** is clicked (or with the service when `TRAFFIC_AUTOSTART=true`). It logs only when the traffic starts and stops.

### 3.8 load-tester

A web page for load tests, at http://localhost:8089, served by a Spring Boot web application with no
database, built from `load-tester/`. Package `com.example.loadtester`.

| Setting on the page | Meaning |
|---|---|
| Threads | Requests in flight at once. Each thread sends a request, waits for the answer or the timeout, pauses for the think time and sends the next |
| Duration (minutes) | How long the test runs, ramp-up included |
| Ramp-up (seconds) | The threads start one after another over this time |
| Think time (ms) | Pause of each thread after every answer |
| Max requests / second | Ceiling over all threads together; 0 = the server's ceiling (`LOADTEST_MAX_RPS`) |
| Request timeout (ms) | A request with no answer by then counts as a timeout |
| Endpoints | Ticked ready-made requests and custom ones (service, method, path, JSON body, weight). Each request picks one at random by weight. `{{rand:A-B}}` and `{{customer}}` in a path or body become a random number and customer name |

The ready-made endpoints are reads (`GET /api/items`, `/api/items/{id}`, `/api/orders`, `/api/checkout`,
`/api/checkout/summary`, `/api/payments`, `/api/shipments`) and one write, `POST /api/checkout`, which
places real orders and uses up stock (then answers 409 until restocked).

`LoadTestRunner` runs one test at a time on a fixed pool of the plan's threads, with a shared rate
limiter; `LoadTestStats` keeps fixed-size counters (outcomes, latency histogram, one slot per second for
the charts), so the tester's memory does not grow with the length of a test. A request counts as OK
(2xx/3xx), 4xx, 5xx, timeout or connection error; only 5xx bodies are read, for their `message`.
The page polls `GET /api/load-test` every second.

Limits no test can pass: `LOADTEST_MAX_THREADS`, `LOADTEST_MAX_DURATION_MINUTES`, `LOADTEST_MAX_RPS`,
`LOADTEST_MAX_TIMEOUT_MS` (§4.2). A test names a service from its configured list and a path on it,
so it can reach only the four shop services. It logs when a test starts (with its settings), once a
minute while it runs (`WARN` when there were errors), and when it ends.

## 4. Deployment view

The system is deployed with `docker compose` (`docker-compose.yml`). All containers are on the
bridge network `app-network`.

| Container | Built from / image | Host port | Starts after | Notes |
|---|---|---|---|---|
| `postgres` | `postgres:16-alpine` | none (5432 internal) | n/a | No volume: `docker compose down` discards all data. Health check: `pg_isready`. |
| `pgbouncer` | `pgbouncer/Dockerfile` | none (6432 internal) | `postgres` healthy | Transaction pooling, one server connection |
| `inventory-service` | `inventory-service/Dockerfile` | 8081 | `pgbouncer` started | Also serves the dashboard at `/` |
| `order-service` | `order-service/Dockerfile` | 8082 | `pgbouncer`, `inventory-service` started | `INVENTORY_BASE_URL=http://inventory-service:8081`; `INVENTORY_RESILIENCE4J` (compose default `false`); mounts `/var/run/docker.sock` |
| `payment-service` | `payment-service/Dockerfile` | 8083 | `pgbouncer`, `order-service` started | `ORDER_BASE_URL=http://order-service:8082` |
| `shipping-service` | `shipping-service/Dockerfile` | 8084 | `pgbouncer`, `inventory-service` started | `INVENTORY_BASE_URL=http://inventory-service:8081`; `INVENTORY_RESILIENCE4J` (compose default `false`) |
| `load-tester` | `load-tester/Dockerfile` | 8089 | none | No database. `INVENTORY_BASE_URL`, `ORDER_BASE_URL`, `PAYMENT_BASE_URL`, `SHIPPING_BASE_URL` (compose service names); `LOADTEST_*` limits; 0.5 CPU, 384 MB (`LOADTEST_CPUS`, `LOADTEST_MEMORY`) |
| `loadgenerator` | `loadgenerator/Dockerfile` | 8085 | `order-service`, `payment-service`, `shipping-service` started | No database. `ORDER_BASE_URL`, `PAYMENT_BASE_URL`, `SHIPPING_BASE_URL`, `INVENTORY_BASE_URL` (compose service names); `TRAFFIC_AUTOSTART` (compose default `false`) |

All six service images are built in two stages: Maven 3.9.6 on Eclipse Temurin 21 builds the jar, and
an Eclipse Temurin 21 JRE runs it. `depends_on` only orders start-up. It does not wait for a
service to be ready.

The Java services share one block of limits in `docker-compose.yml` (`x-shop-jvm`): at most
`SHOP_SERVICE_CPUS` (0.75) CPU and `SHOP_SERVICE_MEMORY` (512m) each, the heap capped at 60% of that
(`JAVA_TOOL_OPTIONS` from `SHOP_JAVA_OPTS`, so each JVM prints `Picked up JAVA_TOOL_OPTIONS` at start-up),
and `restart: unless-stopped`: Docker starts a service again if it exits, but not one stopped on purpose
(Docker Desktop Stop, `docker compose stop`). Under load a service's CPU and memory climb to its limits
and it answers more slowly; the other containers on the host keep their share. `postgres` and
`pgbouncer` have no limits and no restart policy.

### 4.1 Technology stack

| Concern | Choice |
|---|---|
| Language / runtime | Java 17 language level, run on Temurin 21 |
| Framework | Spring Boot 3.2.4 (web, data-jpa; aop in `inventory-service`, `order-service` and `shipping-service`; actuator in `order-service`, `payment-service` and `shipping-service`). `loadgenerator`: web only. |
| Persistence | Hibernate via Spring Data JPA; schema maintained by `spring.jpa.hibernate.ddl-auto=update` at start-up (no migration tool) |
| Connection pooling | HikariCP in each shop service (`inventory-pool`, `order-pool`, `payment-pool`, `shipping-pool`, 10 connections each, 5 s acquire timeout), then PgBouncer |
| Request threads | Tomcat. 16 in `order-service` and `shipping-service` (`server.tomcat.threads.max`), with `StuckThreadDetectionValve` (10 s); Tomcat's default elsewhere |
| Service-to-service HTTP | Spring `RestClient` (`InventoryClient` in `order-service` and `shipping-service`, `OrderClient` in `payment-service`); `java.net.http.HttpClient` in `loadgenerator` |
| Resilience | Resilience4j 2.2.0 (`resilience4j-spring-boot3`) in `order-service` and `shipping-service`: circuit breaker `inventory`, used only while switched on (§7.4) |
| Telemetry | Acme telemetry SDK 2.3.1, vendored under `libs/` in `inventory-service` and `order-service` (none in `payment-service`, `shipping-service` or `loadgenerator`) |
| Container metrics | docker-java 3.3.4 (`order-service`) |
| Dashboard | Static HTML and JavaScript served by `inventory-service` |

### 4.2 Configuration

| Variable | Service | Default | Purpose |
|---|---|---|---|
| `SERVER_PORT` | all | 8081 / 8082 / 8083 / 8084 / 8085 | HTTP port |
| `SPRING_DATASOURCE_URL` | the four shop services | `jdbc:postgresql://pgbouncer:6432/shop?prepareThreshold=0` | Database, through PgBouncer |
| `SPRING_DATASOURCE_USERNAME` / `_PASSWORD` | the four shop services | `shop` / `shop` | Database credentials |
| `INVENTORY_BASE_URL` | order-service, shipping-service, loadgenerator | `http://localhost:8081` (compose: `http://inventory-service:8081`) | Base URL of `inventory-service` |
| `INVENTORY_RESILIENCE4J` | order-service, shipping-service | `false` (property `inventory.resilience4j`; compose: `${INVENTORY_RESILIENCE4J:-false}`) | How the service calls `inventory-service` at start-up: `false` plain HTTP with no read timeout, `true` Resilience4j (§7.4). Logged at start-up (`Calls to inventory-service: ...`). Switched while the service runs from the dashboard checkboxes, `PUT /api/checkout/settings` or `PUT /api/shipments/settings`, until it restarts. |
| `ORDER_BASE_URL` | payment-service, loadgenerator | `http://localhost:8082` (compose: `http://order-service:8082`) | Base URL of `order-service` |
| `PAYMENT_BASE_URL`, `SHIPPING_BASE_URL` | loadgenerator | `http://localhost:8083`, `http://localhost:8084` (compose: service names) | Base URLs of `payment-service` and `shipping-service` |
| `TRAFFIC_AUTOSTART` | loadgenerator | `false` (property `traffic.autostart`) | Start the simulated customers with the service. When `false`, they wait for Start customers on the dashboard's Customer traffic card. |
| `TRAFFIC_SHOPPERS` | loadgenerator | `8` (property `traffic.shoppers`) | Shoppers checking out at the same time |
| `LOADTEST_MAX_THREADS` | load-tester | `200` | Most threads a test may use |
| `LOADTEST_MAX_DURATION_MINUTES` | load-tester | `60` | Longest test |
| `LOADTEST_MAX_RPS` | load-tester | `2000` | Requests per second over all threads, whatever a test asks; `0` = no ceiling |
| `LOADTEST_MAX_TIMEOUT_MS` | load-tester | `30000` | Longest request timeout a test may set |
| `LOADTEST_CPUS`, `LOADTEST_MEMORY` | load-tester (compose only) | `0.5`, `384m` | The load-tester container's limits |
| `SHOP_SERVICE_CPUS`, `SHOP_SERVICE_MEMORY` | inventory, order, payment, shipping, loadgenerator (compose only) | `0.75`, `512m` | Each container's CPU and memory limit |
| `SHOP_JAVA_OPTS` | same (compose only) | `-XX:MaxRAMPercentage=60` | JVM options, passed as `JAVA_TOOL_OPTIONS` |

Fixed settings, not exposed as variables: `inventory.timeout-ms=2000` (the Resilience4j read timeout)
and the circuit breaker settings (§7.4), in `order-service` and `shipping-service`
`application.properties`; `server.tomcat.threads.max=16` in the same two services.

`prepareThreshold=0` turns off server-side prepared statements. PgBouncer's transaction pooling
requires this.

## 5. Data architecture

### 5.1 Ownership

There is one database (`shop`), and each table has exactly one owning service. No service reads or
writes another service's tables. Data crosses the service boundary only through the HTTP API, and
there are no foreign keys between services' tables.

| Table | Owner | Contents |
|---|---|---|
| `item` | inventory-service | `id`, `name`, `quantity` (on the shelf), `unit_price`, `bin` (warehouse location, e.g. `A-03`) |
| `stock_movement` | inventory-service | The stock ledger: `id`, `item_id`, `delta` (+/- units), `reason`, `at` |
| `checkouts` | order-service | `id`, `customer`, `coupon_code`, `status` (`PENDING` / `CONFIRMED` / `FAILED`), `units`, `subtotal`, `volume_discount`, `coupon_discount`, `tax`, `total`, `failure_reason`, `pending_reason` (e.g. `waiting for inventory-service`), `basket` (e.g. `5x1,7x2`: item id x units), `created_at` |
| `product_order` | order-service | Order lines: `id`, `product_name`, `price`, `quantity`, `checkout_id` (null for direct orders), `item_id` (inventory item, by id) |
| `payment` | payment-service | One row per checkout: `id`, `checkout_id`, `customer`, `amount`, `order_status` (`CONFIRMED`, or `PENDING` when paid before its stock was reserved), `captured_at` |
| `shipment` | shipping-service | One row per checkout: `id`, `checkout_id`, `customer`, `address`, `status` (`BOOKED` / `QUEUED`), `basket` (e.g. `5x1,7x2`), `pick_list` (e.g. `B-02: 1 x Wireless Mouse; C-01: 2 x USB-C Hub`, from `inventory-service` names and bins at booking; null while `QUEUED`), `booked_at` |

`payment.customer` and `payment.amount` are copied from `order-service` (`GET /api/checkout/{id}`)
when the payment is taken. `shipment.checkout_id`, `customer` and `basket` are taken as the caller
sends them and are not checked with `order-service`. `loadgenerator` has no tables.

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
order-service ───── Hikari "order-pool" (10) ─────┤
                                                  ├─► PgBouncer :6432 ─► 1 server connection ─► Postgres :5432
payment-service ─── Hikari "payment-pool" (10) ───┤    (transaction pooling)
shipping-service ── Hikari "shipping-pool" (10) ──┘
```

| PgBouncer setting | Value | Effect |
|---|---|---|
| `pool_mode` | `transaction` | A client holds the server connection only while its transaction runs |
| `default_pool_size` / `max_db_connections` | 1 / 1 | One connection to Postgres for the whole system |
| `max_client_conn` | 200 | Client sessions PgBouncer accepts (the four Hikari pools together use at most 40) |
| `query_wait_timeout` | 5 s | A query that waits longer than this for the connection is refused |

**Consequence:** at any moment, at most one transaction from any service runs against Postgres.
All database work in the four shop services is serialised through that one connection. A transaction that
stays open delays every other database call in **every** service, and calls that wait more than 5 s
are refused. Stock reconciliation keeps one read-only transaction open for its whole run (see §6.5).
`loadgenerator` has no database, so it keeps running; its simulated customers see the shop's calls
fail.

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
reason (`out of stock`, `invalid basket`, `internal error`, or, when `inventory-service` cannot be
used, `inventory-service not reachable`, `inventory-service did not answer` or `circuit breaker open`)
and writes it to `order-audit`. If a release call fails, the error is logged with the units to return by hand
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

### 6.7 Checkout while inventory-service is unavailable

What happens depends on how `order-service` calls `inventory-service` (§7.4):

- **Resilience4j off (default).** If `inventory-service` cannot be reached, each reservation is tried
  3 times, then the checkout is failed as in §6.2, with the reason `inventory-service not reachable`,
  and answers 503 with the failed checkout's id. If `inventory-service` accepts the connection but does
  not answer (a hung or paused container), the call has no read timeout: the request waits, holding
  one of `order-service`'s 16 request threads, for as long as `inventory-service` takes (C13).
- **Resilience4j on.** A reservation gives up after 2 s, or at once while the circuit breaker is open.
  `CheckoutWorkflow.hold` releases what was already reserved and accepts the checkout as `PENDING`
  (`pending_reason` `waiting for inventory-service`), priced from the items' last known prices; it
  answers 202 and the `order-trace` step outcome is `pending`. Every 10 s, `PendingCheckouts` runs the
  `PENDING` checkouts through the normal steps again, oldest first, once the breaker lets calls
  through; it reserves the stock, prices the basket at the current prices and confirms it. A checkout
  for an item `order-service` has never seen cannot be priced and fails as without Resilience4j.

### 6.8 Payment

`POST /api/payments` on `payment-service` with `{checkoutId}`. `payment-service` refuses a checkout
already paid, then asks `order-service` for the checkout (`GET /api/checkout/{id}`, 3 s read timeout,
no retry):

| `order-service` answers | Payment |
|---|---|
| `CONFIRMED`, or `PENDING` with a total | Saved with the checkout's `customer`, `total` and status; 201 |
| `PENDING` with total 0 (still being processed) | Refused, 409: try again shortly |
| `FAILED` | Refused, 422: the order could not be placed |
| 404 | Refused, 400 |
| No answer within 3 s, or not reachable | Fails, 503 |

`payment-service` does not call `inventory-service`. While `inventory-service` is down it keeps
working, unless `order-service` itself stops answering (§6.7, C13).

### 6.9 Shipment

`POST /api/shipments` on `shipping-service` with the checkout id, customer, address and basket lines.
`shipping-service` refuses a checkout already shipped, then looks each line's item up in
`inventory-service` and saves the shipment `BOOKED` with its pick list (201). When
`inventory-service` is unavailable it behaves as checkout does (§6.7): without Resilience4j it answers
503 (or waits, if `inventory-service` hangs); with Resilience4j on it saves the shipment `QUEUED`
without a pick list (202), and `ShippingService.bookQueued` books it once `inventory-service` answers
again, every 10 s, oldest first.

## 7. Cross-cutting concerns

### 7.1 Logging

All services log to the console only. Log collection is left to the container runtime.

| Stream | Written by | Notes |
|---|---|---|
| Class loggers | Application classes | Standard Spring Boot layout, with source file and line |
| `order-trace` | `WorkflowTrace` (order-service) | One line per checkout step or direct order, tagged with where it was recorded |
| `order-audit` | `CheckoutAudit` (order-service) | Finance audit trail: confirmed, cancelled, invoice check failed |
| Console prints | `PackingSlipPrinter`, `StockService`, `SupplierFeedImporter`, `StockReconciliation` | Plain text for the dock, buyers, supplier managers and stock team. Errors start with `ERROR`. |
| Stuck requests | Tomcat `StuckThreadDetectionValve` (order-service, shipping-service) | WARN when a request thread has served the same request for more than 10 s, with the thread's stack and the number of threads that may be stuck |

[LOG_SCENARIOS.md](../LOG_SCENARIOS.md) lists the lines each feature produces.

### 7.2 Telemetry

`TelemetryAspect` in `inventory-service` and `order-service` wraps public methods of controllers,
services and components and reports one span per call (`Class.method`, duration) to the Acme
telemetry SDK. The SDK buffers spans and exports them in batches of 5. In this deployment the
exporter reports each batch to the console. No collector endpoint is configured. `payment-service`,
`shipping-service` and `loadgenerator` have no such aspect.

### 7.3 Health and metrics

| Service | Endpoint | Content |
|---|---|---|
| order-service | `/actuator/health` | Spring Boot health (includes the database) |
| order-service | `/actuator/unified-metrics` | JVM memory and threads, plus container CPU and memory from the Docker Engine |
| order-service | `/actuator/circuitbreakers` | State of the circuit breaker `inventory` |
| inventory-service | none | Actuator is not included |
| payment-service | `/actuator/health` | Spring Boot health (includes the database, not `order-service`) |
| shipping-service | `/actuator/health` | Spring Boot health (includes the database, not `inventory-service`) |
| shipping-service | `/actuator/circuitbreakers` | State of the circuit breaker `inventory` |
| loadgenerator | none | Actuator is not included; `GET /api/traffic` shows what the simulated customers saw in the last 60 s |

Health does not cover the services called: `order-service` and `shipping-service` report `UP` while
every checkout or shipment fails because `inventory-service` is down, and `payment-service` reports
`UP` while `order-service` is not answering. Once `order-service` or `shipping-service` has used up its
16 request threads (C13), its health endpoint does not answer either. The circuit breaker state is
also returned by `GET /api/checkout/settings` and `GET /api/shipments/settings`, and shown on the
dashboard.

### 7.4 Service-to-service resilience

`InventoryClient` (order-service → inventory-service, and shipping-service → inventory-service, each
with its own copy and its own circuit breaker) works in one of two modes. The start value is
`INVENTORY_RESILIENCE4J` (default `false`); the dashboard's checkboxes, `PUT /api/checkout/settings`
or `PUT /api/shipments/settings` switch it while the service runs. Each change is logged
(`Calls to inventory-service changed: ...`).

| Setting | Resilience4j off (default) | Resilience4j on |
|---|---|---|
| Connect timeout | 1 s | 1 s |
| Read timeout | **None**: the call waits as long as `inventory-service` takes to answer | 2 s (`inventory.timeout-ms`) |
| Retries | Up to 3 attempts, only when the service cannot be reached (connection refused, unknown host, connect timeout); pause 250 ms × attempt number | None: one attempt |
| Circuit breaker | None | `inventory`: count-based window of the last 10 calls, at least 5 calls, opens at 50 % failures, stays open 15 s, then lets 2 calls through (half-open) and closes again if they succeed. Only "not reachable / no answer" and 5xx answers count as failures. |
| Not retried, not counted | Any HTTP response, including 404 and 409 | 404 and 409 are normal answers |
| When `inventory-service` is unavailable | `InventoryUnavailableException` (reason `inventory-service not reachable`): checkout and shipment answer 503 | `InventoryUnavailableException` (reason `inventory-service did not answer` or `circuit breaker open`): checkout accepted as `PENDING`, shipment `QUEUED`, both 202 |

Circuit breaker state changes are logged as WARN (`Circuit breaker 'inventory' moved from CLOSED to
OPEN`). The full status mapping is in
[API_CONTRACTS.md §8](API_CONTRACTS.md#8-error-handling-between-services).

`OrderClient` (payment-service → order-service): connect timeout 1 s, read timeout 3 s, no retries, no
circuit breaker. When `order-service` does not answer in time or cannot be reached, the payment
answers 503 and nothing is saved.

`loadgenerator` gives up on each call after 5 s (2 s to connect) and retries failed payments and
shipments itself (§3.7).

### 7.5 Error responses

Each controller maps its own exceptions to a JSON body with `timestamp`, `status` and `message`
(`inventory-service` adds `error`). Exceptions without a handler fall back to Spring Boot's default
error response.

### 7.6 Security

- No endpoint requires authentication or authorisation.
- CORS allows every origin on every controller.
- Database credentials are plain-text defaults in `application.properties` and `pgbouncer/userlist.txt`.
- `order-service` mounts the Docker socket, which gives the container full control of the Docker Engine.
- Anyone who can open port 8089 can start a load test, within the `LOADTEST_*` limits.

The system is meant for internal and test environments in this form.

## 8. Constraints and known limitations

| # | Constraint / limitation | Impact |
|---|---|---|
| C1 | **One database connection for the whole system** (PgBouncer, pool size 1, transaction pooling) | All database work in the four shop services is serialised. A long or stuck transaction in any service blocks the other services' database calls, which are refused after 5 s. Stock reconciliation holds a transaction for its whole run. |
| C2 | **Checkout is not atomic across services** | If `order-service` stops in the middle of a checkout, the checkout stays `PENDING` and the stock already reserved is not released. The ledger then shows `reserved for checkout {id}` with no matching release. |
| C3 | **Failed releases need a person** | If `inventory-service` cannot be reached while a failed checkout is being compensated, the units stay reserved. The error log names them. |
| C4 | **`order-service` depends on `inventory-service` being up** | Checkout and packing slips need `inventory-service`. Direct orders, order lists and checkout history do not (see [API_CONTRACTS.md §9](API_CONTRACTS.md#9-failure-impact-by-dependency)). |
| C5 | **The dashboard is served by `inventory-service`** | If `inventory-service` is down, the dashboard cannot be loaded, including its order and checkout cards, even though `order-service` is up. The same goes for the payment, shipping and customer traffic cards. A page that is already open keeps calling the other services. |
| C6 | **Direct orders do not touch stock** | `POST /api/orders` and `DELETE /api/orders/{id}` record and remove order lines only. Stock is reserved only by checkout. |
| C7 | **Copied item data is not updated** | A checkout copies the item's name and price into `product_order` when the stock is reserved. Later renames or price changes in `inventory-service` do not change existing orders. |
| C8 | **No persistence across restarts of the stack** | `postgres` has no volume. `docker compose down` discards all data, and the services re-seed on next start. |
| C9 | **Schema changes are applied by Hibernate at start-up** | `ddl-auto=update` adds tables and columns but never drops or renames them. There is no versioned migration. |
| C10 | **`shipping-service` depends on `inventory-service`, and `payment-service` on `order-service`** | Without Resilience4j, every shipment fails with 503 while `inventory-service` is down. Every payment needs an answer from `order-service` within 3 s; while `order-service` is down or out of request threads, every payment fails with 503. The health endpoints do not show either (§7.3). See scenario 9 in [LOG_SCENARIOS.md](../LOG_SCENARIOS.md#9-inventory-service-goes-down-three-cases). |
| C11 | **Payments and shipments are not part of checkout** | `order-service` does not call `payment-service` or `shipping-service`. A payment takes its amount and customer from `order-service`; a shipment's customer and basket lines are taken as the caller sends them and are not checked with `order-service`. |
| C12 | **The Resilience4j setting is not kept** | A switch made from the dashboard, `PUT /api/checkout/settings` or `PUT /api/shipments/settings` is held in memory, separately in each service. When the service restarts, it goes back to `INVENTORY_RESILIENCE4J`. |
| C13 | **No read timeout on calls to `inventory-service` by default, and 16 request threads** | With Resilience4j off, a call to an `inventory-service` that accepts connections but does not answer waits for ever, holding a request thread. Under steady traffic, `order-service` and `shipping-service` use up their 16 threads within about 30–60 s and then answer nothing, health included; `payment-service`'s calls to `order-service` then time out (503). Tomcat logs the stuck threads every 10 s. Everything recovers about 50 s after `inventory-service` answers again. |
| C14 | **A `PENDING` checkout is priced from the last known prices** | With Resilience4j on, a checkout accepted while `inventory-service` is unavailable is priced from the prices `order-service` last saw (kept in memory only, so lost on restart). It can be paid at that price; when it is confirmed later it is priced again at the current prices, so the payment and the final total can differ. It can also still fail later (e.g. out of stock) after it was paid; nothing refunds the payment. A checkout for an item `order-service` has not seen since it started fails as without Resilience4j. |

## 9. Related documents

- [API_CONTRACTS.md](API_CONTRACTS.md): every endpoint's contract, its consumers, the service
  dependency map, data lineage, and the failure impact of each dependency.
- [RUNBOOK.md](RUNBOOK.md): the incidents seen in production-like runs, and how to recover from each.
- [README.md](../README.md): how to run the system.
- [LOG_SCENARIOS.md](../LOG_SCENARIOS.md): the log lines each feature writes. Scenario 9 recreates
  an `inventory-service` outage from the dashboard in three cases: stopped, hung without Resilience4j,
  and hung with Resilience4j.
