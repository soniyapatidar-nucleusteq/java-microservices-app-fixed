package com.example.inventory;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Applies the "Prediction scenarios" card to the stock and item calls (the ones order-service's checkout
 * and shipping-service make). A call chosen for a warning is held up for a moment and logged as slow; a call
 * chosen for an error is refused with HTTP 503 and logged at ERROR. The scenario's own endpoints
 * (/api/prediction) are never touched, so the card keeps working while calls fail.
 * Registered in {@link PredictionConfig}, not as a Spring component, so CallTrackerAspect does not count it.
 */
public class PredictionFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(PredictionFilter.class);
    private static final int SLOW_MIN_MS = 300, SLOW_MAX_MS = 900;

    private final PredictionScenario scenario;

    public PredictionFilter(PredictionScenario scenario) {
        this.scenario = scenario;
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain) throws IOException, ServletException {
        Instant now = Instant.now();
        double errorPct = scenario.errorPct(now);
        double warningPct = scenario.warningPct(now);
        if (errorPct <= 0 && warningPct <= 0) {
            chain.doFilter(req, res);
            return;
        }
        HttpServletRequest request = (HttpServletRequest) req;
        String call = request.getMethod() + " " + request.getRequestURI();
        double roll = ThreadLocalRandom.current().nextDouble() * 100;
        if (roll < errorPct) {
            scenario.countError();
            log.error("Stock request failed: {} returned 503, injected by the prediction scenario (error level {}%)",
                call, Math.round(errorPct));
            HttpServletResponse response = (HttpServletResponse) res;
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setContentType("application/json");
            response.getWriter().write("{\"status\":503,\"error\":\"ServiceUnavailable\","
                + "\"message\":\"inventory-service failed this call (prediction scenario)\"}");
            return;
        }
        if (ThreadLocalRandom.current().nextDouble() * 100 < warningPct) {
            long started = System.currentTimeMillis();
            try {
                Thread.sleep(ThreadLocalRandom.current().nextInt(SLOW_MIN_MS, SLOW_MAX_MS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            scenario.countWarning();
            log.warn("Slow stock response: {} took {} ms, retrying may be needed (injected by the prediction scenario, warning level {}%)",
                call, System.currentTimeMillis() - started, Math.round(warningPct));
        }
        chain.doFilter(req, res);
    }
}
