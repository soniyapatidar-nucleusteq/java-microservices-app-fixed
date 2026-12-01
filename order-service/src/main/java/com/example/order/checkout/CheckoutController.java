package com.example.order.checkout;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/checkout")
@CrossOrigin(origins = "*")
public class CheckoutController {

    private static final Logger log = LoggerFactory.getLogger(CheckoutController.class);

    private final CheckoutWorkflow workflow;
    private final CheckoutRepository checkouts;
    private final CustomerSummary summaries;
    private final InventoryClient inventory;

    public CheckoutController(CheckoutWorkflow workflow, CheckoutRepository checkouts, CustomerSummary summaries,
                              InventoryClient inventory) {
        this.workflow = workflow;
        this.checkouts = checkouts;
        this.summaries = summaries;
        this.inventory = inventory;
    }

    /** 201 when confirmed; 202 when accepted as PENDING because inventory-service is unavailable. */
    @PostMapping
    public ResponseEntity<Checkout> checkout(@RequestBody CheckoutRequest request) {
        Checkout checkout = workflow.run(request);
        HttpStatus status = checkout.getStatus() == Checkout.Status.PENDING ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(checkout);
    }

    /** How checkout calls inventory-service: resilience4j true (timeout, circuit breaker, fallback) or false. */
    public record Settings(Boolean resilience4j, String circuitBreaker) {}

    @GetMapping("/settings")
    public Settings settings() {
        return new Settings(inventory.isResilience4j(), inventory.circuitBreakerState());
    }

    @PutMapping("/settings")
    public Settings updateSettings(@RequestBody Settings settings) {
        if (settings == null || settings.resilience4j() == null) {
            throw new InvalidCheckoutException("Send resilience4j: true or false");
        }
        inventory.setResilience4j(settings.resilience4j());
        return settings();
    }

    @GetMapping
    public List<Checkout> recent() {
        return workflow.recent();
    }

    @GetMapping("/summary")
    public CustomerSummary.Summary summary(@RequestParam String customer) {
        return summaries.of(customer);
    }

    @PostMapping("/{id}/slip")
    public Map<String, Object> reprintSlip(@PathVariable Long id) {
        return Map.of("checkout", id, "printed", workflow.reprintSlip(id));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Checkout> one(@PathVariable Long id) {
        return checkouts.findById(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    @ExceptionHandler(InvalidCheckoutException.class)
    public ResponseEntity<Map<String, Object>> invalid(InvalidCheckoutException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(OutOfStockException.class)
    public ResponseEntity<Map<String, Object>> outOfStock(OutOfStockException e) {
        return error(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(InventoryUnavailableException.class)
    public ResponseEntity<Map<String, Object>> unavailable(InventoryUnavailableException e) {
        ResponseEntity<Map<String, Object>> answer = error(HttpStatus.SERVICE_UNAVAILABLE,
            "The order could not be placed: " + e.getReason() + ". Please try again shortly.");
        if (e.getCheckoutId() == null) {
            return answer;
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>(answer.getBody());
        body.put("checkout", e.getCheckoutId());   // recorded as FAILED
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> failed(RuntimeException e, HttpServletRequest request) {
        log.error("{} {} failed", request.getMethod(), request.getRequestURI(), e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "The request could not be completed");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of(
            "timestamp", Instant.now().toString(),
            "status", status.value(),
            "message", message
        ));
    }
}
