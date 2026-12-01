package com.example.shipping;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/shipments")
@CrossOrigin(origins = "*")
public class ShipmentController {

    private final ShippingService service;
    private final ShipmentRepository shipments;
    private final InventoryClient inventory;

    public ShipmentController(ShippingService service, ShipmentRepository shipments, InventoryClient inventory) {
        this.service = service;
        this.shipments = shipments;
        this.inventory = inventory;
    }

    /** 201 when booked; 202 when QUEUED because inventory-service is unavailable. */
    @PostMapping
    public ResponseEntity<Shipment> book(@RequestBody ShipmentRequest request) {
        Shipment shipment = service.book(request);
        HttpStatus status = shipment.getStatus() == Shipment.Status.QUEUED ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(shipment);
    }

    @GetMapping
    public List<Shipment> recent() {
        return service.recent();
    }

    /** How shipping calls inventory-service: resilience4j true (timeout, circuit breaker, fallback) or false. */
    public record Settings(Boolean resilience4j, String circuitBreaker) {}

    @GetMapping("/settings")
    public Settings settings() {
        return new Settings(inventory.isResilience4j(), inventory.circuitBreakerState());
    }

    @PutMapping("/settings")
    public Settings updateSettings(@RequestBody Settings settings) {
        if (settings == null || settings.resilience4j() == null) {
            throw new InvalidShipmentException("Send resilience4j: true or false");
        }
        inventory.setResilience4j(settings.resilience4j());
        return settings();
    }

    @GetMapping("/{id}")
    public ResponseEntity<Shipment> one(@PathVariable Long id) {
        return shipments.findById(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    @ExceptionHandler(InvalidShipmentException.class)
    public ResponseEntity<Map<String, Object>> invalid(InvalidShipmentException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(InventoryUnavailableException.class)
    public ResponseEntity<Map<String, Object>> unavailable(InventoryUnavailableException e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "The shipment could not be booked: " + e.getReason()
            + ". Please try again shortly.");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of(
            "timestamp", Instant.now().toString(),
            "status", status.value(),
            "message", message
        ));
    }
}
