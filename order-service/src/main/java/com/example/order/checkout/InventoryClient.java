package com.example.order.checkout;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * inventory-service's stock API, called in one of two ways (inventory.resilience4j, switchable at runtime):
 *
 *   off (default)  a plain call: 1 s to connect, then no read timeout, so the call waits for as long as
 *                  inventory-service takes to answer. A call that cannot reach the service (refused, unknown
 *                  host) is retried with a growing pause.
 *   on             Resilience4j: a 2 s read timeout, behind the circuit breaker "inventory". Once enough
 *                  calls fail, the breaker opens and calls fail at once without reaching inventory-service.
 *
 * A call the service answers is never retried: a 409 means the stock is not there, a 404 that the item
 * does not exist. Every item inventory-service returns is remembered, with its price, so a checkout can
 * still be priced while inventory-service is unavailable (CheckoutWorkflow.hold).
 */
@Component
public class InventoryClient {

    private static final Logger log = LoggerFactory.getLogger(InventoryClient.class);
    static final int ATTEMPTS = 3;
    private static final long PAUSE_MS = 250;

    private final RestClient plain;
    private final RestClient guarded;
    private final CircuitBreaker breaker;
    private final Map<Long, StockItem> lastKnown = new ConcurrentHashMap<>();
    private volatile boolean resilience4j;

    public InventoryClient(@Value("${inventory.base-url}") String baseUrl,
                           @Value("${inventory.resilience4j}") boolean resilience4j,
                           @Value("${inventory.timeout-ms}") int timeoutMs,
                           CircuitBreakerRegistry breakers) {
        SimpleClientHttpRequestFactory noReadTimeout = new SimpleClientHttpRequestFactory();
        noReadTimeout.setConnectTimeout(1000);
        this.plain = RestClient.builder().baseUrl(baseUrl).requestFactory(noReadTimeout).build();
        SimpleClientHttpRequestFactory timeouts = new SimpleClientHttpRequestFactory();
        timeouts.setConnectTimeout(1000);
        timeouts.setReadTimeout(timeoutMs);
        this.timeoutMs = timeoutMs;
        this.guarded = RestClient.builder().baseUrl(baseUrl).requestFactory(timeouts).build();
        this.breaker = breakers.circuitBreaker("inventory");
        this.breaker.getEventPublisher().onStateTransition(event -> log.warn("Circuit breaker '{}' moved from {} to {}",
            event.getCircuitBreakerName(), event.getStateTransition().getFromState(),
            event.getStateTransition().getToState()));
        this.resilience4j = resilience4j;
        log.info("Calls to inventory-service: {}", describe(resilience4j));
    }

    /** An inventory item as inventory-service returns it. */
    public record StockItem(Long id, String name, int quantity, double unitPrice, String bin) {}

    /** inventory-service has no item with this id (any more). */
    public static class NoSuchItemException extends RuntimeException {
        NoSuchItemException(long itemId) { super("There is no inventory item " + itemId); }
    }

    public StockItem reserve(long itemId, int units, long checkout) {
        return remember(call("reserve", itemId, http -> http.post()
            .uri("/api/stock/{id}/reserve?units={units}&checkout={checkout}", itemId, units, checkout)
            .retrieve()
            .onStatus(status -> status.value() == 409, (request, response) -> {
                throw new OutOfStockException(itemId, units);
            })
            .onStatus(status -> status.value() == 404, (request, response) -> {
                throw new InvalidCheckoutException("There is no inventory item " + itemId);
            })
            .body(StockItem.class)));
    }

    public StockItem getItem(long itemId) {
        return remember(call("look up", itemId, http -> http.get()
            .uri("/api/items/{id}", itemId)
            .retrieve()
            .onStatus(status -> status.value() == 404, (request, response) -> {
                throw new NoSuchItemException(itemId);
            })
            .body(StockItem.class)));
    }

    public StockItem release(long itemId, int units, long checkout) {
        return call("release", itemId, http -> http.post()
            .uri("/api/stock/{id}/release?units={units}&checkout={checkout}", itemId, units, checkout)
            .retrieve()
            .body(StockItem.class));
    }

    /** The item as inventory-service last returned it, or null if it never has. */
    public StockItem lastKnown(long itemId) {
        return lastKnown.get(itemId);
    }

    public boolean isResilience4j() {
        return resilience4j;
    }

    public void setResilience4j(boolean on) {
        boolean was = resilience4j;
        resilience4j = on;
        log.info("Calls to inventory-service changed: {} (was: {})", describe(on), describe(was));
    }

    /** CLOSED, OPEN or HALF_OPEN. */
    public String circuitBreakerState() {
        return breaker.getState().name();
    }

    /** False while Resilience4j is on and the circuit breaker is open: a call would fail at once. */
    public boolean callsPermitted() {
        return !resilience4j || breaker.getState() != CircuitBreaker.State.OPEN;
    }

    private StockItem remember(StockItem item) {
        if (item != null && item.id() != null) {
            lastKnown.put(item.id(), item);
        }
        return item;
    }

    private <T> T call(String action, long itemId, Function<RestClient, T> request) {
        if (resilience4j) {
            try {
                return breaker.executeSupplier(() -> request.apply(guarded));
            } catch (CallNotPermittedException e) {
                throw new InventoryUnavailableException("circuit breaker open",
                    "circuit breaker 'inventory' is OPEN, inventory-service was not called to " + action + " item " + itemId, e);
            } catch (ResourceAccessException e) {
                if (timedOut(e)) {
                    throw new InventoryUnavailableException("inventory-service did not answer",
                        "inventory-service did not answer within " + guardedTimeoutSeconds() + " s to " + action
                            + " item " + itemId, e);
                }
                throw new InventoryUnavailableException("inventory-service not reachable",
                    "inventory-service is not reachable to " + action + " item " + itemId + " (" + rootCause(e) + ")", e);
            }
        }
        ResourceAccessException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                return request.apply(plain);
            } catch (ResourceAccessException e) {
                last = e;
                log.warn("inventory-service is not reachable to {} item {} (attempt {}/{}): {}",
                    action, itemId, attempt, ATTEMPTS, rootCause(e));
                pause(PAUSE_MS * attempt);
            }
        }
        throw new InventoryUnavailableException("inventory-service not reachable",
            "inventory-service is not reachable: could not " + action + " item " + itemId + " after " + ATTEMPTS
                + " attempts (" + rootCause(last) + ")", last);
    }

    private int timeoutMs;

    private long guardedTimeoutSeconds() {
        return Math.max(1, timeoutMs / 1000);
    }

    /** A read timeout: inventory-service accepted the connection but did not answer. */
    private static boolean timedOut(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketTimeoutException && String.valueOf(t.getMessage()).contains("Read timed out")) {
                return true;
            }
        }
        return false;
    }

    /** e.g. "UnknownHostException: inventory-service" or "ConnectException: Connection refused". */
    private static String rootCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    private static String describe(boolean resilience4j) {
        return resilience4j
            ? "Resilience4j (2 s timeout, circuit breaker 'inventory', fallback)"
            : "plain HTTP, no read timeout";
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
