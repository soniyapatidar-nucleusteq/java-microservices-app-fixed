package com.example.loadgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Simulated customers of the shop, all the time, the way the shop's business customers use it:
 *
 *   shoppers   check out a basket of one item (order-service), then think for 3-6 s
 *   payers     pay each checkout 10-30 s after it was placed (payment-service); a failed payment is
 *              tried again a few seconds later
 *   warehouse  books the shipment of each paid checkout 5-15 s later (shipping-service); a failed
 *              booking is tried again a few seconds later
 *   supplier   every 10 s checks the stock (inventory-service) and delivers 40 more of any item below 25
 *
 * Every call gives up after 5 s, as a customer would. What they saw is counted in TrafficStats.
 */
@Component
public class CustomerTraffic {

    private static final Logger log = LoggerFactory.getLogger(CustomerTraffic.class);
    private static final String CHECKOUT = "order-service: POST /api/checkout";
    private static final String PAYMENT = "payment-service: POST /api/payments";
    private static final String SHIPMENT = "shipping-service: POST /api/shipments";
    private static final String RESTOCK = "inventory-service: supplier restock";
    private static final String[] CUSTOMERS = {"acme-corp", "globex", "initech", "umbrella", "hooli", "wonka",
        "stark-industries", "wayne-enterprises", "cyberdyne", "soylent"};
    private static final String[] ADDRESSES = {"12 Harbour Road", "4 Mill Lane", "88 Station Street",
        "1 Market Square", "27 Park Avenue", "9 Canal Wharf"};
    private static final int PAYERS = 3, PACKERS = 3, MAX_ATTEMPTS = 20;
    private static final Duration PATIENCE = Duration.ofSeconds(5);

    private final HttpClient http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(2))
        .build();
    private final ObjectMapper json;
    private final TrafficStats stats;
    private final String orderUrl, paymentUrl, shippingUrl, inventoryUrl;
    private final boolean autostart;
    private final int shoppers;

    private final DelayQueue<Job> toPay = new DelayQueue<>();
    private final DelayQueue<Job> toShip = new DelayQueue<>();
    private volatile boolean running;
    private ExecutorService customers;

    public CustomerTraffic(ObjectMapper json, TrafficStats stats,
                           @Value("${shop.order-url}") String orderUrl, @Value("${shop.payment-url}") String paymentUrl,
                           @Value("${shop.shipping-url}") String shippingUrl,
                           @Value("${shop.inventory-url}") String inventoryUrl,
                           @Value("${traffic.autostart}") boolean autostart, @Value("${traffic.shoppers}") int shoppers) {
        this.json = json;
        this.stats = stats;
        this.orderUrl = orderUrl;
        this.paymentUrl = paymentUrl;
        this.shippingUrl = shippingUrl;
        this.inventoryUrl = inventoryUrl;
        this.autostart = autostart;
        this.shoppers = shoppers;
    }

    /** A checkout on its way through payment and shipping. */
    record Job(long checkoutId, String customer, long itemId, int units, int attempts, long dueAt) implements Delayed {
        Job later(long minMs, long maxMs, boolean failed) {
            return new Job(checkoutId, customer, itemId, units, failed ? attempts + 1 : 0, now() + between(minMs, maxMs));
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(dueAt - now(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(dueAt, ((Job) other).dueAt);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startWithTheService() {
        if (autostart) {
            start();
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        customers = Executors.newFixedThreadPool(shoppers + PAYERS + PACKERS + 1);
        for (int i = 0; i < shoppers; i++) customers.submit(() -> loop(this::shop));
        for (int i = 0; i < PAYERS; i++) customers.submit(() -> loop(this::pay));
        for (int i = 0; i < PACKERS; i++) customers.submit(() -> loop(this::ship));
        customers.submit(() -> loop(this::restock));
        log.info("Customer traffic started: {} shoppers, {} payers, {} warehouse workers, 1 supplier",
            shoppers, PAYERS, PACKERS);
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        customers.shutdownNow();
        log.info("Customer traffic stopped");
    }

    public boolean isRunning() {
        return running;
    }

    private void loop(Runnable customer) {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                customer.run();
            } catch (RuntimeException e) {
                log.debug("Simulated customer step failed", e);
            }
        }
    }

    private void shop() {
        String customer = CUSTOMERS[ThreadLocalRandom.current().nextInt(CUSTOMERS.length)];
        long itemId = 1 + ThreadLocalRandom.current().nextInt(10);
        int units = 1 + ThreadLocalRandom.current().nextInt(2);
        Answer answer = post(CHECKOUT, orderUrl + "/api/checkout", "{\"customer\":\"" + customer
            + "\",\"lines\":[{\"itemId\":" + itemId + ",\"quantity\":" + units + "}]}");
        if (answer.status == 201 || answer.status == 202) {
            long id = answer.body.path("id").asLong();
            toPay.put(new Job(id, customer, itemId, units, 0, now() + between(10_000, 30_000)));
        }
        think(3000, 6000);
    }

    private void pay() {
        Job job = next(toPay);
        if (job == null) return;
        Answer answer = post(PAYMENT, paymentUrl + "/api/payments", "{\"checkoutId\":" + job.checkoutId() + "}");
        if (answer.status == 201) {
            toShip.put(job.later(5_000, 15_000, false));
        } else if (answer.status == 409 || answer.failed()) {
            retry(toPay, job);   // not priced yet, or the payment failed: the customer tries again
        }
        think(500, 1500);
    }

    private void ship() {
        Job job = next(toShip);
        if (job == null) return;
        Answer answer = post(SHIPMENT, shippingUrl + "/api/shipments", "{\"checkoutId\":" + job.checkoutId()
            + ",\"customer\":\"" + job.customer() + "\",\"address\":\""
            + ADDRESSES[ThreadLocalRandom.current().nextInt(ADDRESSES.length)]
            + "\",\"lines\":[{\"itemId\":" + job.itemId() + ",\"quantity\":" + job.units() + "}]}");
        if (answer.failed()) {
            retry(toShip, job);
        }
        think(500, 1500);
    }

    private void restock() {
        Answer stock = send(RESTOCK, HttpRequest.newBuilder(URI.create(inventoryUrl + "/api/items")).GET());
        if (stock.status == 200) {
            List<String> rows = new ArrayList<>();
            for (JsonNode item : stock.body) {
                if (item.path("quantity").asInt() < 25) {
                    rows.add(item.path("name").asText() + ";40;" + String.format(java.util.Locale.ROOT, "%.2f", item.path("unitPrice").asDouble()));
                }
            }
            if (!rows.isEmpty()) {
                send(RESTOCK, HttpRequest.newBuilder(URI.create(inventoryUrl + "/api/supplier-feed?supplier=acme-wholesale"))
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString("name;quantity;unitPrice\n" + String.join("\n", rows))));
            }
        }
        think(10_000, 10_000);
    }

    private void retry(DelayQueue<Job> queue, Job job) {
        if (job.attempts() + 1 < MAX_ATTEMPTS) {
            queue.put(job.later(2_000, 5_000, true));
        }
    }

    private Job next(DelayQueue<Job> queue) {
        try {
            return queue.poll(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private Answer post(String call, String url, String body) {
        return send(call, HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    /** One call, counted in TrafficStats. */
    private Answer send(String call, HttpRequest.Builder request) {
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> response = http.send(request.timeout(PATIENCE).build(),
                HttpResponse.BodyHandlers.ofString());
            long millis = System.currentTimeMillis() - start;
            int status = response.statusCode();
            JsonNode body = parse(response.body());
            if (status >= 500) {
                stats.record(call, TrafficStats.Outcome.FAILED, millis, "HTTP " + status + ": " + body.path("message").asText());
            } else if (status >= 400) {
                stats.record(call, TrafficStats.Outcome.REFUSED, millis, null);
            } else {
                stats.record(call, status == 202 ? TrafficStats.Outcome.FALLBACK : TrafficStats.Outcome.OK, millis, null);
            }
            return new Answer(status, body);
        } catch (HttpTimeoutException e) {
            stats.record(call, TrafficStats.Outcome.FAILED, System.currentTimeMillis() - start,
                "no answer within " + PATIENCE.toSeconds() + " s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            stats.record(call, TrafficStats.Outcome.FAILED, System.currentTimeMillis() - start,
                "could not connect: " + e.getClass().getSimpleName());
        }
        return new Answer(0, json.nullNode());
    }

    private JsonNode parse(String body) {
        try {
            return body.isEmpty() ? json.nullNode() : json.readTree(body);
        } catch (Exception e) {
            return json.nullNode();
        }
    }

    record Answer(int status, JsonNode body) {
        boolean failed() { return status == 0 || status >= 500; }
    }

    private static void think(long minMs, long maxMs) {
        try {
            Thread.sleep(between(minMs, maxMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long between(long minMs, long maxMs) {
        return minMs >= maxMs ? minMs : ThreadLocalRandom.current().nextLong(minMs, maxMs);
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
