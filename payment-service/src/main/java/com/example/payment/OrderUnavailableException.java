package com.example.payment;

/** order-service could not be asked about the checkout: not reachable, or no answer in time. */
public class OrderUnavailableException extends RuntimeException {

    private final String reason;

    /** reason: short, for the API answer, e.g. "order-service did not answer within 3 s". */
    public OrderUnavailableException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }
}
