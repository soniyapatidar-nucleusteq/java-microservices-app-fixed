package com.example.shipping;

import jakarta.persistence.*;

import java.time.Instant;

/** One confirmed checkout booked for delivery: what to pick, from which bins, and where it goes. */
@Entity
public class Shipment {

    /** BOOKED: the pick list is ready. QUEUED: accepted while inventory-service was unavailable, booked later. */
    public enum Status { BOOKED, QUEUED }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long checkoutId;
    private String customer;
    private String address;
    @Enumerated(EnumType.STRING)
    private Status status;
    /** The basket, e.g. "5x1,7x2" (item id x units), kept to book a QUEUED shipment later. */
    @Column(length = 1000)
    private String basket;
    /** What the warehouse picks, bin by bin, e.g. "B-02: 1 x Wireless Mouse; C-01: 2 x USB-C Hub". */
    @Column(length = 2000)
    private String pickList;
    private Instant bookedAt = Instant.now();

    protected Shipment() {}

    public Shipment(Long checkoutId, String customer, String address, String basket) {
        this.checkoutId = checkoutId;
        this.customer = customer;
        this.address = address;
        this.basket = basket;
        this.status = Status.QUEUED;
    }

    public void book(String pickList) {
        this.pickList = pickList;
        this.status = Status.BOOKED;
        this.bookedAt = Instant.now();
    }

    public Long getId() { return id; }
    public Long getCheckoutId() { return checkoutId; }
    public String getCustomer() { return customer; }
    public String getAddress() { return address; }
    public Status getStatus() { return status; }
    public String getBasket() { return basket; }
    public String getPickList() { return pickList; }
    public Instant getBookedAt() { return bookedAt; }
}
