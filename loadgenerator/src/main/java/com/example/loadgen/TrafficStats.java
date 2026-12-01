package com.example.loadgen;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

/** What the simulated customers saw over the last 60 s, per call. */
@Component
public class TrafficStats {

    static final long WINDOW_MS = 60_000;

    /** ok: 2xx except 202. fallback: 202 (accepted, finished later). refused: 4xx. failed: 5xx, timeout, no connection. */
    enum Outcome { OK, FALLBACK, REFUSED, FAILED }

    record Sample(long at, String call, Outcome outcome, long millis, String error) {}

    /** One row of the dashboard's Customer traffic card. */
    public record Row(String call, int requests, int ok, int fallback, int refused, int failed, long avgMillis,
                      String lastFailure) {}

    private static final List<String> CALLS = List.of(
        "order-service: POST /api/checkout",
        "payment-service: POST /api/payments",
        "shipping-service: POST /api/shipments",
        "inventory-service: supplier restock");

    private final ConcurrentLinkedDeque<Sample> samples = new ConcurrentLinkedDeque<>();

    void record(String call, Outcome outcome, long millis, String error) {
        samples.addLast(new Sample(System.currentTimeMillis(), call, outcome, millis, error));
        prune();
    }

    public List<Row> lastMinute() {
        prune();
        Map<String, List<Sample>> byCall = new LinkedHashMap<>();
        CALLS.forEach(call -> byCall.put(call, new ArrayList<>()));
        for (Sample s : samples) {
            byCall.computeIfAbsent(s.call(), c -> new ArrayList<>()).add(s);
        }
        List<Row> rows = new ArrayList<>();
        byCall.forEach((call, list) -> {
            int ok = 0, fallback = 0, refused = 0, failed = 0;
            long total = 0;
            String lastFailure = null;
            for (Sample s : list) {
                total += s.millis();
                switch (s.outcome()) {
                    case OK -> ok++;
                    case FALLBACK -> fallback++;
                    case REFUSED -> refused++;
                    case FAILED -> { failed++; lastFailure = s.error(); }
                }
            }
            rows.add(new Row(call, list.size(), ok, fallback, refused, failed,
                list.isEmpty() ? 0 : total / list.size(), lastFailure));
        });
        return rows;
    }

    private void prune() {
        long oldest = System.currentTimeMillis() - WINDOW_MS;
        Iterator<Sample> it = samples.iterator();
        while (it.hasNext() && it.next().at() < oldest) {
            it.remove();
        }
    }
}
