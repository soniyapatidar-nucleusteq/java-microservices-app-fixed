package com.example.payment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;

/**
 * order-service's checkout API: payment-service asks it what a checkout costs and who it is for, and never
 * takes the amount from the caller. 1 s to connect, 3 s for the answer, no retries.
 */
@Component
public class OrderClient {

    private static final int TIMEOUT_MS = 3000;

    private final RestClient http;

    public OrderClient(@Value("${order.base-url}") String baseUrl) {
        SimpleClientHttpRequestFactory timeouts = new SimpleClientHttpRequestFactory();
        timeouts.setConnectTimeout(1000);
        timeouts.setReadTimeout(TIMEOUT_MS);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(timeouts).build();
    }

    /** A checkout as order-service returns it. status: PENDING, CONFIRMED or FAILED. */
    public record Checkout(Long id, String customer, String status, double total) {}

    public Checkout getCheckout(long checkoutId) {
        try {
            return http.get()
                .uri("/api/checkout/{id}", checkoutId)
                .retrieve()
                .onStatus(status -> status.value() == 404, (request, response) -> {
                    throw new InvalidPaymentException("There is no checkout " + checkoutId);
                })
                .body(Checkout.class);
        } catch (ResourceAccessException e) {
            if (timedOut(e)) {
                throw new OrderUnavailableException("order-service did not answer within " + TIMEOUT_MS / 1000 + " s",
                    "order-service did not answer within " + TIMEOUT_MS / 1000 + " s about checkout " + checkoutId, e);
            }
            throw new OrderUnavailableException("order-service not reachable",
                "order-service is not reachable to look up checkout " + checkoutId + " (" + e.getMessage() + ")", e);
        }
    }

    private static boolean timedOut(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException && String.valueOf(t.getMessage()).contains("Read timed out")) {
                return true;
            }
        }
        return false;
    }
}
