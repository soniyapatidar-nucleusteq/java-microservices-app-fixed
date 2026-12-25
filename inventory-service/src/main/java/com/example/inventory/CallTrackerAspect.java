package com.example.inventory;

import com.vendor.calltracker.CallTracker;
import org.aspectj.lang.annotation.After;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * Calls the third-party CallTracker after every public method of this service's controllers,
 * services and components. Not after the reconciliation status, which the dashboard polls every 2 s.
 */
@Aspect
@Component
public class CallTrackerAspect {

    @After("execution(public * com.example.inventory..*(..))"
        + " && (@within(org.springframework.web.bind.annotation.RestController)"
        + " || @within(org.springframework.stereotype.Service)"
        + " || @within(org.springframework.stereotype.Component))"
        + " && !within(com.example.inventory.CallTrackerAspect)"
        + " && !within(com.example.inventory.UnifiedMetricsEndpoint)"
        + " && !execution(* *.status(..))")
    public void afterFunction() {
        CallTracker.record();
    }
}
