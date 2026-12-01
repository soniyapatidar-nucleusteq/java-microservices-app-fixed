package com.example.payment;

/** The checkout's order was not placed (order-service has it FAILED), so there is nothing to pay. */
public class OrderNotPlacedException extends RuntimeException {
    public OrderNotPlacedException(String message) {
        super(message);
    }
}
