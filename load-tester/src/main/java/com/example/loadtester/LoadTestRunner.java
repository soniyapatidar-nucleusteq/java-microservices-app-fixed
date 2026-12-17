package com.example.loadtester;

import com.example.loadtester.LoadTestStats.Outcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Runs one load test at a time: the plan's threads each send a request, wait for the answer (or the
 * timeout), pause for the think time and send the next, until the test's time is up or it is stopped.
 * A shared rate limiter keeps all threads together under the requests-per-second ceiling.
 */
@Component
public class LoadTestRunner {

    private static final Logger log = LoggerFactory.getLogger(LoadTestRunner.class);
    private static final Pattern RAND = Pattern.compile("\\{\\{rand:(\\d+)-(\\d+)}}");
    private static final String[] CUSTOMERS = {"acme-corp", "globex", "initech", "umbrella", "hooli", "wonka",
        "stark-industries", "wayne-enterprises", "cyberdyne", "soylent"};

    public enum State { IDLE, RUNNING, FINISHED, STOPPED }

    public record Tester(long heapUsedMb, long heapMaxMb, double cpuPercent, int liveThreads) {}

    public record Status(State state, String endedBecause, TestPlan plan, Long startedAt, Long endsAt, Long finishedAt,
                         long elapsedSeconds, long remainingSeconds, int activeThreads, double requestsPerSecond,
                         LoadTestStats.Summary total, List<LoadTestStats.Summary> endpoints,
                         List<LoadTestStats.Point> chart, List<LoadTestStats.RecentError> recentErrors, Tester tester) {}

    private final LoadTestProperties limits;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3))
        .build();
    private volatile Run current;

    public LoadTestRunner(LoadTestProperties limits, ObjectMapper json) {
        this.limits = limits;
        this.json = json;
    }

    /** One test, running or done. */
    private final class Run {
        final TestPlan plan;
        final long startedAt = System.currentTimeMillis();
        final long endsAt;
        final LoadTestStats stats;
        final RateLimiter limiter;
        final int totalWeight;
        final AtomicInteger active = new AtomicInteger();
        final ExecutorService workers;
        final ScheduledExecutorService clock;
        volatile State state = State.RUNNING;
        volatile String endedBecause;
        volatile long finishedAt;

        Run(TestPlan plan) {
            this.plan = plan;
            this.endsAt = startedAt + Math.round(plan.durationMinutes() * 60_000);
            this.stats = new LoadTestStats(plan, startedAt);
            this.limiter = new RateLimiter(plan.requestsPerSecond());
            this.totalWeight = plan.endpoints().stream().mapToInt(TestPlan.Endpoint::weight).sum();
            this.workers = Executors.newFixedThreadPool(plan.threads(), named("load-test-", false));
            this.clock = Executors.newSingleThreadScheduledExecutor(named("load-test-clock", true));
        }

        boolean going() {
            return state == State.RUNNING && System.currentTimeMillis() < endsAt;
        }

        TestPlan.Endpoint pick() {
            int n = ThreadLocalRandom.current().nextInt(totalWeight);
            for (TestPlan.Endpoint e : plan.endpoints()) {
                n -= e.weight();
                if (n < 0) return e;
            }
            return plan.endpoints().get(0);
        }
    }

    public synchronized Status start(TestPlan requested) {
        if (current != null && current.state == State.RUNNING) {
            throw new IllegalStateException("A load test is already running; stop it first");
        }
        TestPlan plan = requested.checked(limits);
        for (TestPlan.Endpoint e : plan.endpoints()) {
            try {
                uri(e);
            } catch (IllegalArgumentException bad) {
                throw new IllegalArgumentException("Not a usable path for " + e.service() + ": '" + e.path() + "'");
            }
        }
        Run run = new Run(plan);
        current = run;
        long rampMs = plan.rampUpSeconds() * 1000L;
        for (int i = 0; i < plan.threads(); i++) {
            long delay = plan.threads() == 1 ? 0 : rampMs * i / plan.threads();
            run.workers.submit(() -> work(run, delay));
        }
        run.clock.schedule(() -> end(run, State.FINISHED, "its time was up"), run.endsAt - run.startedAt,
            TimeUnit.MILLISECONDS);
        run.clock.scheduleAtFixedRate(() -> logMinute(run), 60, 60, TimeUnit.SECONDS);
        log.info("Load test started: {} threads for {} min (ramp-up {} s, think time {} ms, {}, timeout {} ms) on {}",
            plan.threads(), minutes(plan.durationMinutes()), plan.rampUpSeconds(), plan.thinkTimeMs(),
            plan.requestsPerSecond() > 0 ? "at most " + plan.requestsPerSecond() + " requests/s" : "no request rate limit",
            plan.timeoutMs(), plan.endpoints().stream()
                .map(e -> e.label() + (e.weight() > 1 ? " (weight " + e.weight() + ")" : ""))
                .collect(Collectors.joining(", ")));
        return status();
    }

    public Status stop() {
        Run run = current;
        if (run != null) end(run, State.STOPPED, "it was stopped from the page");
        return status();
    }

    @PreDestroy
    void shutdown() {
        Run run = current;
        if (run != null) end(run, State.STOPPED, "the load tester shut down");
    }

    private void end(Run run, State state, String because) {
        synchronized (this) {
            if (run.state != State.RUNNING) return;
            run.state = state;
            run.endedBecause = because;
            run.finishedAt = System.currentTimeMillis();
        }
        run.workers.shutdownNow();   // interrupts the requests still waiting for an answer
        run.clock.shutdownNow();
        LoadTestStats.Summary t = run.stats.total();
        log.info("Load test {} because {}, after {} s: {} requests ({} ok, {} 4xx, {} 5xx, {} timeouts, "
                + "{} connection errors), avg {} ms, p95 {} ms, max {} ms",
            state == State.FINISHED ? "finished" : "stopped", because, (run.finishedAt - run.startedAt) / 1000,
            t.requests(), t.ok(), t.clientErrors(), t.serverErrors(), t.timeouts(), t.connectionErrors(),
            t.avgMillis(), t.p95Millis(), t.maxMillis());
    }

    private void logMinute(Run run) {
        if (run.state != State.RUNNING) return;
        LoadTestStats.Summary t = run.stats.total();
        long errors = t.serverErrors() + t.timeouts() + t.connectionErrors();
        long minute = (System.currentTimeMillis() - run.startedAt) / 60_000;
        String line = String.format(Locale.ROOT, "Load test minute %d: %d requests so far, %.1f/s in the last minute, "
                + "%d errors (%d 5xx, %d timeouts, %d connection), p95 %d ms, %d threads sending",
            minute, t.requests(), run.stats.requestsPerSecond(60, System.currentTimeMillis()), errors,
            t.serverErrors(), t.timeouts(), t.connectionErrors(), t.p95Millis(), run.active.get());
        if (errors > 0) log.warn(line); else log.info(line);
    }

    private void work(Run run, long delayMs) {
        try {
            if (delayMs > 0) Thread.sleep(delayMs);
            run.active.incrementAndGet();
            try {
                while (run.going() && !Thread.currentThread().isInterrupted()) {
                    run.limiter.acquire();
                    if (!run.going()) break;
                    call(run, run.pick());
                    if (run.plan.thinkTimeMs() > 0) Thread.sleep(run.plan.thinkTimeMs());
                }
            } finally {
                run.active.decrementAndGet();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("A load test thread stopped: {}", e.toString());
        }
    }

    private void call(Run run, TestPlan.Endpoint e) throws InterruptedException {
        String label = e.label();
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(e))
            .timeout(Duration.ofMillis(run.plan.timeoutMs()));
        if (e.body() != null) {
            request.header("Content-Type", "application/json")
                .method(e.method(), HttpRequest.BodyPublishers.ofString(fill(e.body()), StandardCharsets.UTF_8));
        } else {
            request.method(e.method(), HttpRequest.BodyPublishers.noBody());
        }
        long start = System.nanoTime();
        try {
            // Keep only the body of a 5xx (for its message); every other body is read and dropped.
            HttpResponse<String> response = http.send(request.build(), info -> info.statusCode() >= 500
                ? HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
                : HttpResponse.BodySubscribers.replacing(""));
            long millis = elapsed(start);
            int status = response.statusCode();
            if (status >= 500) {
                run.stats.record(label, Outcome.SERVER_ERROR, millis, "HTTP " + status + message(response.body()));
            } else if (status >= 400) {
                run.stats.record(label, Outcome.CLIENT_ERROR, millis, null);
            } else {
                run.stats.record(label, Outcome.OK, millis, null);
            }
        } catch (HttpConnectTimeoutException ex) {
            run.stats.record(label, Outcome.CONNECTION, elapsed(start), "could not connect within 3 s");
        } catch (HttpTimeoutException ex) {
            run.stats.record(label, Outcome.TIMEOUT, elapsed(start), "no answer within " + run.plan.timeoutMs() + " ms");
        } catch (ConnectException ex) {
            run.stats.record(label, Outcome.CONNECTION, elapsed(start), "could not connect: connection refused");
        } catch (java.io.IOException ex) {
            if (Thread.currentThread().isInterrupted() || run.state != State.RUNNING) return;
            run.stats.record(label, Outcome.CONNECTION, elapsed(start),
                "connection failed: " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
    }

    private String message(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            JsonNode node = json.readTree(body);
            String text = node.path("message").asText(node.path("error").asText(""));
            if (!text.isBlank()) return ": " + shorten(text);
        } catch (Exception ignored) {
            // not JSON: show the start of the text
        }
        return ": " + shorten(body.strip());
    }

    private static String shorten(String s) {
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    private URI uri(TestPlan.Endpoint e) {
        String base = limits.services().get(e.service());
        return URI.create(stripSlash(base) + fill(e.path()));
    }

    /** Replaces {{rand:A-B}} with a whole number from A to B and {{customer}} with a customer name. */
    static String fill(String template) {
        if (!template.contains("{{")) return template;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Matcher m = RAND.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            long a = Long.parseLong(m.group(1)), b = Long.parseLong(m.group(2));
            long low = Math.min(a, b), high = Math.max(a, b);
            m.appendReplacement(out, Long.toString(random.nextLong(low, high + 1)));
        }
        m.appendTail(out);
        return out.toString().replace("{{customer}}", CUSTOMERS[random.nextInt(CUSTOMERS.length)]);
    }

    public Status status() {
        Run run = current;
        Tester tester = tester();
        if (run == null) {
            return new Status(State.IDLE, null, null, null, null, null, 0, 0, 0, 0, null, List.of(), List.of(),
                List.of(), tester);
        }
        long now = run.state == State.RUNNING ? System.currentTimeMillis() : run.finishedAt;
        return new Status(run.state, run.endedBecause, run.plan, run.startedAt, run.endsAt,
            run.state == State.RUNNING ? null : run.finishedAt,
            (now - run.startedAt) / 1000, Math.max(0, (run.endsAt - now) / 1000), run.active.get(),
            run.state == State.RUNNING ? Math.round(run.stats.requestsPerSecond(5, now) * 10) / 10.0 : 0,
            run.stats.total(), run.stats.endpoints(), run.stats.chart(now), run.stats.recentErrors(), tester);
    }

    private static Tester tester() {
        Runtime rt = Runtime.getRuntime();
        double cpu = -1;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            cpu = os.getProcessCpuLoad();
        }
        return new Tester((rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20,
            cpu < 0 ? -1 : Math.round(cpu * 1000) / 10.0, ManagementFactory.getThreadMXBean().getThreadCount());
    }

    private static String minutes(double m) {
        return m == Math.rint(m) ? Long.toString((long) m) : Double.toString(m);
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static long elapsed(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static ThreadFactory named(String prefix, boolean single) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, single ? prefix : prefix + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** Hands out evenly spaced send slots, so all threads together stay under the ceiling. 0 = no ceiling. */
    static final class RateLimiter {
        private final long intervalNanos;
        private final AtomicLong next = new AtomicLong(System.nanoTime());

        RateLimiter(int perSecond) {
            this.intervalNanos = perSecond > 0 ? 1_000_000_000L / perSecond : 0;
        }

        void acquire() throws InterruptedException {
            if (intervalNanos == 0) return;
            long now = System.nanoTime();
            // An idle spell earns no burst: the next slot is never earlier than now.
            long slot = Math.max(now, next.getAndAccumulate(intervalNanos, (prev, step) -> Math.max(prev, now) + step));
            long wait = slot - now;
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
        }
    }
}
