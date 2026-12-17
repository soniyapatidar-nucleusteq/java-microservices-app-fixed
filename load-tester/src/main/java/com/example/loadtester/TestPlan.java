package com.example.loadtester;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One load test, as the page sends it.
 *
 * @param threads              requests in flight at the same time (each thread sends, waits for the answer, sends again)
 * @param durationMinutes      how long the test runs, ramp-up included
 * @param rampUpSeconds        threads start one after another over this time, instead of all at once
 * @param thinkTimeMs          pause of each thread after every answer (0 = none)
 * @param requestsPerSecond    ceiling over all threads; 0 = the server's ceiling only
 * @param timeoutMs            a request with no answer by then counts as a timeout
 * @param endpoints            what to call; each thread picks one at random for every request, by weight
 */
public record TestPlan(int threads, double durationMinutes, int rampUpSeconds, int thinkTimeMs,
                       int requestsPerSecond, int timeoutMs, List<Endpoint> endpoints) {

    /** A request to one shop service. path and body may hold {{rand:1-10}} and {{customer}}. */
    public record Endpoint(String service, String method, String path, String body, int weight) {

        String label() {
            return service + ": " + method + " " + path;
        }
    }

    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");
    private static final int MAX_ENDPOINTS = 20, MAX_BODY = 10_000;

    /** The plan with defaults filled in, or IllegalArgumentException naming what is wrong. */
    TestPlan checked(LoadTestProperties limits) {
        if (threads < 1 || threads > limits.maxThreads()) {
            throw new IllegalArgumentException("Threads must be between 1 and " + limits.maxThreads());
        }
        if (!(durationMinutes > 0) || durationMinutes > limits.maxDurationMinutes()) {
            throw new IllegalArgumentException("Duration must be more than 0 and at most "
                + limits.maxDurationMinutes() + " minutes");
        }
        if (rampUpSeconds < 0 || rampUpSeconds >= durationMinutes * 60) {
            throw new IllegalArgumentException("Ramp-up must be at least 0 s and shorter than the test");
        }
        if (thinkTimeMs < 0 || thinkTimeMs > 60_000) {
            throw new IllegalArgumentException("Think time must be between 0 and 60000 ms");
        }
        int ceiling = limits.maxRequestsPerSecond();
        if (requestsPerSecond < 0 || (ceiling > 0 && requestsPerSecond > ceiling)) {
            throw new IllegalArgumentException("Requests per second must be between 0 (no limit of its own) and "
                + (ceiling > 0 ? ceiling : "any number"));
        }
        int timeout = timeoutMs == 0 ? Math.min(10_000, limits.maxTimeoutMs()) : timeoutMs;
        if (timeout < 100 || timeout > limits.maxTimeoutMs()) {
            throw new IllegalArgumentException("Request timeout must be between 100 and " + limits.maxTimeoutMs() + " ms");
        }
        if (endpoints == null || endpoints.isEmpty()) {
            throw new IllegalArgumentException("Pick at least one endpoint");
        }
        if (endpoints.size() > MAX_ENDPOINTS) {
            throw new IllegalArgumentException("At most " + MAX_ENDPOINTS + " endpoints per test");
        }
        List<Endpoint> clean = new ArrayList<>();
        for (Endpoint e : endpoints) {
            clean.add(checked(e, limits));
        }
        return new TestPlan(threads, durationMinutes, rampUpSeconds, thinkTimeMs,
            effectiveRps(limits), timeout, List.copyOf(clean));
    }

    /** The plan's own ceiling, or the server's when the plan has none. 0 = unlimited. */
    private int effectiveRps(LoadTestProperties limits) {
        if (requestsPerSecond > 0) return requestsPerSecond;
        return limits.maxRequestsPerSecond();
    }

    private static Endpoint checked(Endpoint e, LoadTestProperties limits) {
        if (e == null || e.service() == null || !limits.services().containsKey(e.service())) {
            throw new IllegalArgumentException("Unknown service" + (e == null ? "" : " '" + e.service() + "'")
                + ": use one of " + limits.services().keySet());
        }
        String method = e.method() == null ? "GET" : e.method().trim().toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("Method must be one of " + METHODS + ", not '" + e.method() + "'");
        }
        String path = e.path() == null ? "" : e.path().trim();
        // Only a path on the named service: no other host, no climbing out of it.
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("..") || path.contains("@")
            || path.contains("\\") || path.chars().anyMatch(c -> c <= ' ')) {
            throw new IllegalArgumentException("Path must start with / and stay on " + e.service() + ": '" + path + "'");
        }
        String body = e.body() == null || e.body().isBlank() ? null : e.body();
        if (body != null && body.length() > MAX_BODY) {
            throw new IllegalArgumentException("Request body is longer than " + MAX_BODY + " characters");
        }
        int weight = e.weight() == 0 ? 1 : e.weight();
        if (weight < 1 || weight > 100) {
            throw new IllegalArgumentException("Weight must be between 1 and 100");
        }
        return new Endpoint(e.service(), method, path, body, weight);
    }
}
