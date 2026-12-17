package com.example.loadtester;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** The load test page's API: limits and ready-made endpoints, start, stop, and what the test sees. */
@RestController
@RequestMapping("/api/load-test")
public class LoadTestController {

    /** A ready-made endpoint the page offers as a checkbox. */
    public record Preset(String service, String method, String path, String body, boolean writes, boolean ticked,
                         String note) {}

    public record Config(Map<String, String> services, int maxThreads, int maxDurationMinutes,
                         int maxRequestsPerSecond, int maxTimeoutMs, List<Preset> presets) {}

    private static final List<Preset> PRESETS = List.of(
        new Preset("inventory-service", "GET", "/api/items", null, false, true, "all items"),
        new Preset("inventory-service", "GET", "/api/items/{{rand:1-10}}", null, false, false, "one item"),
        new Preset("order-service", "GET", "/api/orders", null, false, true, "all orders"),
        new Preset("order-service", "GET", "/api/checkout", null, false, true, "recent checkouts"),
        new Preset("order-service", "GET", "/api/checkout/summary?customer={{customer}}", null, false, false,
            "one customer's summary"),
        new Preset("order-service", "POST", "/api/checkout",
            "{\"customer\":\"{{customer}}\",\"lines\":[{\"itemId\":{{rand:1-10}},\"quantity\":{{rand:1-2}}}]}",
            true, false, "places orders: uses up stock, then answers 409"),
        new Preset("payment-service", "GET", "/api/payments", null, false, true, "all payments"),
        new Preset("shipping-service", "GET", "/api/shipments", null, false, true, "all shipments"));

    private final LoadTestRunner runner;
    private final LoadTestProperties limits;

    public LoadTestController(LoadTestRunner runner, LoadTestProperties limits) {
        this.runner = runner;
        this.limits = limits;
    }

    @GetMapping("/config")
    public Config config() {
        return new Config(limits.services(), limits.maxThreads(), limits.maxDurationMinutes(),
            limits.maxRequestsPerSecond(), limits.maxTimeoutMs(), PRESETS);
    }

    @GetMapping
    public LoadTestRunner.Status status() {
        return runner.status();
    }

    @PostMapping("/start")
    public LoadTestRunner.Status start(@RequestBody TestPlan plan) {
        return runner.start(plan);
    }

    @PostMapping("/stop")
    public LoadTestRunner.Status stop() {
        return runner.stop();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(Map.of("message", "The test settings are not valid JSON"));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> busy(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", e.getMessage()));
    }
}
