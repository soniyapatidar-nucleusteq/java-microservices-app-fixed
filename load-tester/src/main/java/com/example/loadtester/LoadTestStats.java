package com.example.loadtester;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * What one load test saw. Fixed-size counters only (no list of every request), so the tester's own
 * memory stays flat however long the test runs.
 */
class LoadTestStats {

    /** ok: 2xx/3xx. client error: 4xx (e.g. 409 out of stock). server error: 5xx. timeout / connection: no answer. */
    enum Outcome { OK, CLIENT_ERROR, SERVER_ERROR, TIMEOUT, CONNECTION }

    /** Upper bounds of the latency buckets, in ms; the last bucket takes everything slower. */
    private static final long[] BOUNDS = {1, 2, 3, 5, 7, 10, 15, 20, 30, 50, 75, 100, 150, 200, 300, 500, 750,
        1000, 1500, 2000, 3000, 5000, 7500, 10_000, 15_000, 20_000, 30_000, Long.MAX_VALUE};
    private static final int RECENT_ERRORS = 20, MAX_CHART_POINTS = 300;

    /** Counts and latencies of one endpoint, or of the whole test. */
    static final class Counter {
        final LongAdder[] outcomes = new LongAdder[Outcome.values().length];
        final AtomicLongArray latency = new AtomicLongArray(BOUNDS.length);
        final LongAdder totalMillis = new LongAdder();
        volatile long maxMillis;

        Counter() {
            for (int i = 0; i < outcomes.length; i++) outcomes[i] = new LongAdder();
        }

        void add(Outcome outcome, long millis) {
            outcomes[outcome.ordinal()].increment();
            totalMillis.add(millis);
            latency.incrementAndGet(bucket(millis));
            if (millis > maxMillis) {
                synchronized (this) {
                    if (millis > maxMillis) maxMillis = millis;
                }
            }
        }

        long count(Outcome o) {
            return outcomes[o.ordinal()].sum();
        }

        long total() {
            long n = 0;
            for (LongAdder a : outcomes) n += a.sum();
            return n;
        }

        /** The bucket bound that the given share of requests answered within (approximate percentile). */
        long percentile(double share) {
            long total = 0;
            for (int i = 0; i < BOUNDS.length; i++) total += latency.get(i);
            if (total == 0) return 0;
            long wanted = (long) Math.ceil(total * share), seen = 0;
            for (int i = 0; i < BOUNDS.length; i++) {
                seen += latency.get(i);
                if (seen >= wanted) return i == BOUNDS.length - 1 ? maxMillis : BOUNDS[i];
            }
            return maxMillis;
        }

        Summary summary(String label) {
            long n = total();
            return new Summary(label, n, count(Outcome.OK), count(Outcome.CLIENT_ERROR), count(Outcome.SERVER_ERROR),
                count(Outcome.TIMEOUT), count(Outcome.CONNECTION), n == 0 ? 0 : totalMillis.sum() / n,
                percentile(0.50), percentile(0.95), percentile(0.99), maxMillis);
        }

        private static int bucket(long millis) {
            for (int i = 0; i < BOUNDS.length; i++) {
                if (millis <= BOUNDS[i]) return i;
            }
            return BOUNDS.length - 1;
        }
    }

    public record Summary(String endpoint, long requests, long ok, long clientErrors, long serverErrors,
                          long timeouts, long connectionErrors, long avgMillis, long p50Millis, long p95Millis,
                          long p99Millis, long maxMillis) {}

    /** One point of the chart: requests, errors (5xx, timeouts, connection) and average latency in a span of seconds. */
    public record Point(long second, long requests, long errors, long avgMillis) {}

    public record RecentError(long at, String endpoint, String message) {}

    private final long startedAt;
    private final Counter all = new Counter();
    private final Map<String, Counter> byEndpoint = new LinkedHashMap<>();
    // Per second of the test: requests, errors, summed latency.
    private final AtomicLongArray perSecondRequests, perSecondErrors, perSecondMillis;
    private final Deque<RecentError> recentErrors = new ArrayDeque<>();

    LoadTestStats(TestPlan plan, long startedAt) {
        this.startedAt = startedAt;
        for (TestPlan.Endpoint e : plan.endpoints()) byEndpoint.putIfAbsent(e.label(), new Counter());
        int seconds = (int) Math.ceil(plan.durationMinutes() * 60) + 5;
        perSecondRequests = new AtomicLongArray(seconds);
        perSecondErrors = new AtomicLongArray(seconds);
        perSecondMillis = new AtomicLongArray(seconds);
    }

    void record(String endpoint, Outcome outcome, long millis, String error) {
        all.add(outcome, millis);
        Counter c = byEndpoint.get(endpoint);
        if (c != null) c.add(outcome, millis);
        int second = (int) ((System.currentTimeMillis() - startedAt) / 1000);
        if (second >= 0 && second < perSecondRequests.length()) {
            perSecondRequests.incrementAndGet(second);
            perSecondMillis.addAndGet(second, millis);
            if (isError(outcome)) perSecondErrors.incrementAndGet(second);
        }
        if (error != null) {
            synchronized (recentErrors) {
                recentErrors.addFirst(new RecentError(System.currentTimeMillis(), endpoint, error));
                while (recentErrors.size() > RECENT_ERRORS) recentErrors.removeLast();
            }
        }
    }

    static boolean isError(Outcome o) {
        return o == Outcome.SERVER_ERROR || o == Outcome.TIMEOUT || o == Outcome.CONNECTION;
    }

    Summary total() {
        return all.summary("All endpoints");
    }

    List<Summary> endpoints() {
        List<Summary> rows = new ArrayList<>();
        byEndpoint.forEach((label, c) -> rows.add(c.summary(label)));
        return rows;
    }

    List<RecentError> recentErrors() {
        synchronized (recentErrors) {
            return List.copyOf(recentErrors);
        }
    }

    /** Requests per second over the last whole seconds (the current one is still filling up). */
    double requestsPerSecond(int overSeconds, long now) {
        int current = (int) ((now - startedAt) / 1000);
        int from = Math.max(0, current - overSeconds), to = Math.min(current, perSecondRequests.length());
        if (to <= from) return 0;
        long n = 0;
        for (int s = from; s < to; s++) n += perSecondRequests.get(s);
        return (double) n / (to - from);
    }

    /** The chart from the start of the test up to the last whole second, at most 300 points. */
    List<Point> chart(long now) {
        int seconds = Math.min((int) ((now - startedAt) / 1000), perSecondRequests.length());
        int step = Math.max(1, (int) Math.ceil(seconds / (double) MAX_CHART_POINTS));
        List<Point> points = new ArrayList<>();
        for (int s = 0; s < seconds; s += step) {
            long requests = 0, errors = 0, millis = 0;
            int end = Math.min(seconds, s + step);
            for (int i = s; i < end; i++) {
                requests += perSecondRequests.get(i);
                errors += perSecondErrors.get(i);
                millis += perSecondMillis.get(i);
            }
            int span = end - s;
            points.add(new Point(s, Math.round((double) requests / span), Math.round((double) errors / span),
                requests == 0 ? 0 : millis / requests));
        }
        return points;
    }
}
