package com.example.order;

import com.vendor.calltracker.CallTracker;
import org.aspectj.lang.annotation.After;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * Calls the third-party CallTracker after every public method of this service's controllers,
 * services and components. Not after WorkflowTrace (it finds its caller by walking the stack,
 * which the proxy would change) or the actuator metrics endpoint.
 */
@Aspect
@Component
public class CallTrackerAspect {

    @After("execution(public * com.example.order..*(..))"
        + " && (@within(org.springframework.web.bind.annotation.RestController)"
        + " || @within(org.springframework.stereotype.Service)"
        + " || @within(org.springframework.stereotype.Component))"
        + " && !within(com.example.order.CallTrackerAspect)"
        + " && !within(com.example.order.checkout.WorkflowTrace)"
        + " && !within(com.example.order.UnifiedMetricsEndpoint)")
    public void afterFunction() {
        CallTracker.record();
    }
}
