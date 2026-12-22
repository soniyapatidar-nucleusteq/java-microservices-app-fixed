package com.example.inventory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The state of the "Prediction scenarios" card: how many of inventory-service's stock and item calls are
 * made to fail (error level) or to run slow (warning level) right now. Kept in memory only: restarting
 * inventory-service puts everything back to normal.
 *
 * Slow build-up (RAMP): warnings start at once and climb to {@link #WARNING_PEAK_PCT} by 30% of the ramp;
 * errors stay at zero for the first {@link #ERROR_LAG} of the ramp, then climb to the peak at the end.
 * So the warnings come first, as they often do before a real failure.
 * Sudden failure (SUDDEN): errors at the peak level at once, no warnings before.
 * Not annotated as a Spring component on purpose: CallTrackerAspect only watches annotated classes.
 */
public class PredictionScenario {

    public enum Mode { IDLE, RAMP, HOLD, SUDDEN }

    static final double WARNING_PEAK_PCT = 20.0;
    static final double WARNING_FULL_AT = 0.30;   // share of the ramp at which warnings reach their peak
    static final double ERROR_LAG = 0.20;         // share of the ramp with no errors yet

    private Mode mode = Mode.IDLE;
    private Instant startedAt;
    private int rampMinutes = 30;
    private int peakPct = 30;
    private double heldError, heldWarning;
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong warnings = new AtomicLong();

    public synchronized void start(String kind, int minutes, int peak) {
        this.rampMinutes = Math.max(1, Math.min(minutes, 240));
        this.peakPct = Math.max(1, Math.min(peak, 100));
        this.startedAt = Instant.now();
        this.mode = "sudden".equalsIgnoreCase(kind) ? Mode.SUDDEN : Mode.RAMP;
        errors.set(0);
        warnings.set(0);
    }

    public synchronized void hold() {
        if (mode == Mode.RAMP || mode == Mode.SUDDEN) {
            Instant now = Instant.now();
            heldError = errorPct(now);
            heldWarning = warningPct(now);
            mode = Mode.HOLD;
        }
    }

    public synchronized void reset() {
        mode = Mode.IDLE;
        startedAt = null;
        heldError = heldWarning = 0;
    }

    private double progress(Instant now) {
        if (startedAt == null) return 0;
        double total = rampMinutes * 60.0;
        double done = (now.toEpochMilli() - startedAt.toEpochMilli()) / 1000.0;
        return Math.max(0, Math.min(1, done / total));
    }

    /** Percent of calls that fail now. */
    public synchronized double errorPct(Instant now) {
        switch (mode) {
            case RAMP: {
                double p = progress(now);
                return peakPct * Math.max(0, (p - ERROR_LAG) / (1 - ERROR_LAG));
            }
            case SUDDEN: return peakPct;
            case HOLD: return heldError;
            default: return 0;
        }
    }

    /** Percent of calls that run slow and log a warning now. */
    public synchronized double warningPct(Instant now) {
        switch (mode) {
            case RAMP: return WARNING_PEAK_PCT * Math.min(1, progress(now) / WARNING_FULL_AT);
            case HOLD: return heldWarning;
            default: return 0;   // SUDDEN gives no warning, IDLE nothing
        }
    }

    public void countError() { errors.incrementAndGet(); }

    public void countWarning() { warnings.incrementAndGet(); }

    public synchronized Map<String, Object> status() {
        Instant now = Instant.now();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode.name());
        m.put("errorPct", Math.round(errorPct(now) * 10) / 10.0);
        m.put("warningPct", Math.round(warningPct(now) * 10) / 10.0);
        m.put("rampMinutes", rampMinutes);
        m.put("peakPct", peakPct);
        m.put("startedAt", startedAt == null ? null : startedAt.toString());
        m.put("progressPct", mode == Mode.RAMP ? Math.round(progress(now) * 100) : null);
        m.put("injectedErrors", errors.get());
        m.put("injectedWarnings", warnings.get());
        return m;
    }
}
