# Java Microservices App

Four Spring Boot shop services sharing one Postgres database (`postgres` in docker-compose, database
`shop`), and a load generator that plays the shop's customers.
There is ONE database connection for the whole system: every service connects through PgBouncer
(`pgbouncer/`), which holds that single connection and lends it to one transaction at a time.
Data lasts until `docker compose down`.

| Service           | Port | API             | UI                       |
|-------------------|------|-----------------|--------------------------|
| inventory-service | 8081 | `/api/items`, `/api/stock`, `/api/supplier-feed`, `/api/reconciliation` | http://<host>:8081/      |
| order-service     | 8082 | `/api/orders`, `/api/checkout` | (served by inventory UI) |
| payment-service   | 8083 | `/api/payments` | none (API only) |
| shipping-service  | 8084 | `/api/shipments` | none (API only) |
| loadgenerator     | 8085 | `/api/traffic`  | (Customer traffic card on the dashboard) |
| load-tester       | 8089 | `/api/load-test` | http://<host>:8089/      |

inventory-service and order-service seed 10 sample records each when their tables are empty.

## Features
- **Checkout** (order-service): a basket of inventory items for a customer. Reserves the stock in
  inventory-service, prices the basket (volume discount, coupon, tax), records one order per line, and
  releases the stock again if any step fails.
- **Supplier restock feed** (inventory-service): paste a supplier's `name;quantity;unitPrice` feed to add
  delivered units and update prices; rejected rows go to a plain-text reject report on stdout.
- **Packing slips** (order-service): every confirmed checkout prints a slip for the warehouse dock on the
  console, with each item's bin; **Reprint slip** prints it again.
- **Stock reconciliation** (inventory-service): checks every item's shelf count against its stock ledger;
  **Run** / **Cancel** on the dashboard.
- **Payments** (payment-service): **Take payment** for a checkout, one payment per checkout. The amount
  and the customer come from order-service.
- **Shipments** (shipping-service): **Book shipment** for a checkout, with a pick list built from each
  item's warehouse bin in inventory-service.
- **Resilience4j** (order-service, shipping-service): a checkbox on the Order Service and Shipping Service
  cards. Off (the default): calls to inventory-service are plain HTTP with no read timeout. On: a 2 s
  timeout and a circuit breaker; while inventory-service is unavailable, checkouts are accepted as
  PENDING (priced from the last known prices) and shipments are QUEUED, both finished once it is back.
- **Customer traffic** (loadgenerator): simulated business customers check out, pay and get their orders
  shipped, and a supplier restocks, from when you click **Start customers** on the dashboard until you
  click **Stop customers**; the card shows what they saw in the last minute.

- **Load tests** (load-tester): a separate web page at http://localhost:8089 sends as much traffic as you
  set: number of threads, duration in minutes, ramp-up, think time, a requests-per-second ceiling and a
  request timeout, to the endpoints you tick (or custom requests you add). It shows requests per second,
  errors and latency live, per endpoint. See *Load tests* below.

See LOG_SCENARIOS.md for the log lines these produce. Scenario 9 there takes inventory-service down under
customer traffic, with and without Resilience4j.

## Run with Docker
```bash
docker compose up --build
```

## Load tests
Open http://localhost:8089, set the threads and minutes, tick the endpoints and click **Start load test**.
The shop services' CPU and memory rise with the load; **Stop** ends a test early.

Everything runs on the same Docker host as the observability stack, so nothing can take the host down:
- The load tester can only call the four shop services (it picks a service and a path, never a host), and
  it is capped at 0.5 CPU and 384 MB.
- A test cannot go past the limits set in the environment: `LOADTEST_MAX_THREADS` (200),
  `LOADTEST_MAX_DURATION_MINUTES` (60), `LOADTEST_MAX_RPS` (2000 requests/s over all threads),
  `LOADTEST_MAX_TIMEOUT_MS` (30000). The page shows them next to each field.
- The shop's Java services (inventory, order, payment, shipping, loadgenerator) each get at most
  `SHOP_SERVICE_CPUS` (0.75) CPU and `SHOP_SERVICE_MEMORY` (512m), with the heap capped at 60% of that
  (`SHOP_JAVA_OPTS`, default `-XX:MaxRAMPercentage=60`). Under load they slow down and their CPU and
  memory climb to those limits, rather than taking CPU or memory from other containers.
- They restart on their own if they ever exit (`restart: unless-stopped`); a container you stop on purpose
  in Docker Desktop stays stopped.

Change any of these in a `.env` file next to `docker-compose.yml`, e.g. `LOADTEST_MAX_THREADS=400`, then
`docker compose up -d`.

## Run locally (JDK 17+ and Maven required)
Needs the database reachable as in `SPRING_DATASOURCE_URL` (default
`jdbc:postgresql://pgbouncer:6432/shop?prepareThreshold=0`, user/password `shop`). The compose services
publish no host port for it, so for a local run point it at your own Postgres, e.g.
`SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/shop`.
Start inventory-service and order-service, in two terminals, and payment-service, shipping-service and
loadgenerator in more if you need them:
```bash
cd inventory-service && mvn spring-boot:run
cd order-service && mvn spring-boot:run
cd payment-service && mvn spring-boot:run
cd shipping-service && mvn spring-boot:run
cd loadgenerator && mvn spring-boot:run
cd load-tester && mvn spring-boot:run
```
Then open http://localhost:8081/ (or http://<server-ip>:8081/ from another machine;
ports 8081 and 8082 must both be reachable).

## Quick API check
```bash
curl http://localhost:8081/api/items
curl http://localhost:8082/api/orders
curl -X POST http://localhost:8081/api/items -H "Content-Type: application/json" -d '{"name":"Desk Lamp","quantity":5}'
curl http://localhost:8083/api/payments
curl http://localhost:8084/api/shipments
curl http://localhost:8085/api/traffic
curl http://localhost:8089/api/load-test
```
If an action fails in the UI, a red banner at the top now shows the exact URL and error.
