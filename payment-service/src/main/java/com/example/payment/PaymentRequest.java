package com.example.payment;

/** A payment for one checkout. What it costs and who pays come from order-service. */
public record PaymentRequest(Long checkoutId) {}
