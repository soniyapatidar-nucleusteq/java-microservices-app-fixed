package com.example.order.checkout;

import jakarta.persistence.*;

import java.time.Instant;

/** One customer checkout: a basket of items bought together, and how it ended. */
@Entity
@Table(name = "checkouts")
public class Checkout {

    public enum Status { PENDING, CONFIRMED, FAILED }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String customer;
    private String couponCode;
    @Enumerated(EnumType.STRING)
    private Status status = Status.PENDING;
    private int units;
    private double subtotal;
    private double volumeDiscount;
    private double couponDiscount;
    private double tax;
    private double total;
    private String failureReason;
    /** Why a priced checkout is still PENDING: its stock is reserved later (CheckoutWorkflow.hold). */
    private String pendingReason;
    /** The basket as ordered, e.g. "5x1,7x2" (item id x units), kept to finish a PENDING checkout later. */
    @Column(length = 1000)
    private String basket;
    private Instant createdAt = Instant.now();

    protected Checkout() {}

    public Checkout(String customer, String couponCode, int units, String basket) {
        this.customer = customer;
        this.couponCode = couponCode;
        this.units = units;
        this.basket = basket;
    }

    public void confirm(PricingEngine.Quote quote) {
        price(quote);
        this.status = Status.CONFIRMED;
        this.pendingReason = null;
    }

    /** Accepted and priced, but its stock is not reserved yet. */
    public void hold(PricingEngine.Quote quote, String reason) {
        price(quote);
        this.status = Status.PENDING;
        this.pendingReason = reason;
    }

    public void fail(String reason) {
        this.status = Status.FAILED;
        this.failureReason = reason;
        this.pendingReason = null;
    }

    private void price(PricingEngine.Quote quote) {
        this.subtotal = quote.subtotal();
        this.volumeDiscount = quote.volumeDiscount();
        this.couponDiscount = quote.couponDiscount();
        this.tax = quote.tax();
        this.total = quote.total();
    }

    public Long getId() { return id; }
    public String getCustomer() { return customer; }
    public String getCouponCode() { return couponCode; }
    public Status getStatus() { return status; }
    public int getUnits() { return units; }
    public double getSubtotal() { return subtotal; }
    public double getVolumeDiscount() { return volumeDiscount; }
    public double getCouponDiscount() { return couponDiscount; }
    public double getTax() { return tax; }
    public double getTotal() { return total; }
    public String getFailureReason() { return failureReason; }
    public String getPendingReason() { return pendingReason; }
    public String getBasket() { return basket; }
    public Instant getCreatedAt() { return createdAt; }
}
