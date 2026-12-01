package com.example.payment;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@CrossOrigin(origins = "*")
public class PaymentController {

    private final PaymentService service;
    private final PaymentRepository payments;

    public PaymentController(PaymentService service, PaymentRepository payments) {
        this.service = service;
        this.payments = payments;
    }

    @PostMapping
    public ResponseEntity<Payment> capture(@RequestBody PaymentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.capture(request));
    }

    @GetMapping
    public List<Payment> recent() {
        return service.recent();
    }

    @GetMapping("/{id}")
    public ResponseEntity<Payment> one(@PathVariable Long id) {
        return payments.findById(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    @ExceptionHandler(InvalidPaymentException.class)
    public ResponseEntity<Map<String, Object>> invalid(InvalidPaymentException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(CheckoutNotReadyException.class)
    public ResponseEntity<Map<String, Object>> notReady(CheckoutNotReadyException e) {
        return error(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(OrderNotPlacedException.class)
    public ResponseEntity<Map<String, Object>> orderNotPlaced(OrderNotPlacedException e) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
    }

    @ExceptionHandler(OrderUnavailableException.class)
    public ResponseEntity<Map<String, Object>> unavailable(OrderUnavailableException e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "Payment failed: " + e.getReason() + ". Please try again shortly.");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of(
            "timestamp", Instant.now().toString(),
            "status", status.value(),
            "message", message
        ));
    }
}
