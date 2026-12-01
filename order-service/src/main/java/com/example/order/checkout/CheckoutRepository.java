package com.example.order.checkout;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CheckoutRepository extends JpaRepository<Checkout, Long> {
    List<Checkout> findTop20ByOrderByIdDesc();

    List<Checkout> findByCustomerIgnoreCase(String customer);

    /** Checkouts accepted while inventory-service was unavailable, oldest first. */
    List<Checkout> findTop20ByStatusAndPendingReasonIsNotNullOrderByIdAsc(Checkout.Status status);
}
