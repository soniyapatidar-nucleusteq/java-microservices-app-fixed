package com.example.shipping;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ShipmentRepository extends JpaRepository<Shipment, Long> {

    List<Shipment> findTop20ByOrderByIdDesc();

    boolean existsByCheckoutId(Long checkoutId);

    /** Shipments accepted while inventory-service was unavailable, oldest first. */
    List<Shipment> findTop20ByStatusOrderByIdAsc(Shipment.Status status);
}
