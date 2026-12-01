package com.example.order.checkout;

/** inventory-service could not be used: not reachable, no answer in time, or the circuit breaker is open. */
public class InventoryUnavailableException extends RuntimeException {

    private final String reason;

    /** reason: short, for the checkout's failure reason and the API answer, e.g. "inventory-service not reachable". */
    public InventoryUnavailableException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }

    /** The checkout that could not be placed because of it (recorded as FAILED), if any. */
    private Long checkoutId;

    public Long getCheckoutId() {
        return checkoutId;
    }

    public InventoryUnavailableException forCheckout(long checkoutId) {
        this.checkoutId = checkoutId;
        return this;
    }
}
