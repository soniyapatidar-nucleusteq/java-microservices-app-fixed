package com.example.shipping;

/** inventory-service could not be used: not reachable, no answer in time, or the circuit breaker is open. */
public class InventoryUnavailableException extends RuntimeException {

    private final String reason;

    /** reason: short, for the API answer, e.g. "inventory-service not reachable". */
    public InventoryUnavailableException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }
}
