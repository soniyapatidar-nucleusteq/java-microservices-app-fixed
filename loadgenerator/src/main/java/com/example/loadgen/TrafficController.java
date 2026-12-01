package com.example.loadgen;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** The simulated customers: what they saw in the last 60 s, and start / stop. */
@RestController
@RequestMapping("/api/traffic")
@CrossOrigin(origins = "*")
public class TrafficController {

    private final CustomerTraffic traffic;
    private final TrafficStats stats;

    public TrafficController(CustomerTraffic traffic, TrafficStats stats) {
        this.traffic = traffic;
        this.stats = stats;
    }

    public record Status(boolean running, List<TrafficStats.Row> lastMinute) {}

    @GetMapping
    public Status status() {
        return new Status(traffic.isRunning(), stats.lastMinute());
    }

    @PostMapping("/start")
    public Status start() {
        traffic.start();
        return status();
    }

    @PostMapping("/stop")
    public Status stop() {
        traffic.stop();
        return status();
    }
}
