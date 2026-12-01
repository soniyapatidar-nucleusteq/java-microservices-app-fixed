package com.example.payment;

import jakarta.persistence.*;

import java.time.Instant;

/** Money taken from a customer for one checkout. */
@Entity
public class Payment {

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long checkoutId;
    private String customer;
    private double amount;
    /** The checkout's status in order-service when it was paid: CONFIRMED, or PENDING (stock not reserved yet). */
    private String orderStatus;
    private Instant capturedAt = Instant.now();

    protected Payment() {}

    public Payment(Long checkoutId, String customer, double amount, String orderStatus) {
        this.checkoutId = checkoutId;
        this.customer = customer;
        this.amount = amount;
        this.orderStatus = orderStatus;
    }

    public Long getId() { return id; }
    public Long getCheckoutId() { return checkoutId; }
    public String getCustomer() { return customer; }
    public double getAmount() { return amount; }
    public String getOrderStatus() { return orderStatus; }
    public Instant getCapturedAt() { return capturedAt; }
}
