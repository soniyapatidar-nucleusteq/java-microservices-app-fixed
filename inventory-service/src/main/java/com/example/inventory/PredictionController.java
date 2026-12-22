package com.example.inventory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * The buttons of the dashboard's "Prediction scenarios" card. They make inventory-service's own stock and item
 * calls fail or run slow (see {@link PredictionFilter}) so an observability platform has a failure to warn about.
 * Nothing is stored: a restart of inventory-service, or Reset, returns to normal.
 */
@RestController
@RequestMapping("/api/prediction")
@CrossOrigin(origins = "*")
public class PredictionController {

    private static final Logger log = LoggerFactory.getLogger(PredictionController.class);

    private final PredictionScenario scenario;

    public PredictionController(PredictionScenario scenario) {
        this.scenario = scenario;
    }

    /** Named status so the call tracker skips it, like the reconciliation status the dashboard polls. */
    @GetMapping
    public Map<String, Object> status() {
        return scenario.status();
    }

    @PostMapping("/start")
    public Map<String, Object> start(@RequestParam(defaultValue = "ramp") String kind,
                                     @RequestParam(defaultValue = "30") int minutes,
                                     @RequestParam(defaultValue = "30") int peak) {
        scenario.start(kind, minutes, peak);
        log.info("Prediction scenario started: {} to {}% errors over {} minutes", kind, peak, minutes);
        return scenario.status();
    }

    @PostMapping("/hold")
    public Map<String, Object> hold() {
        scenario.hold();
        log.info("Prediction scenario held at the current level");
        return scenario.status();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        scenario.reset();
        log.info("Prediction scenario reset: inventory-service calls are back to normal");
        return scenario.status();
    }
}
