package com.example.payment;

/** The checkout is still being processed by order-service: it has no price yet. */
public class CheckoutNotReadyException extends RuntimeException {
    public CheckoutNotReadyException(String message) {
        super(message);
    }
}
