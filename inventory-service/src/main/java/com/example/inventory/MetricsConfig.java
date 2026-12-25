package com.example.inventory;

import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Keeps the monitoring calls out of the request figures. /actuator/** is how metrics are read, not shop traffic:
 * counted, a scrape every minute (and the 4 s that /actuator/unified-metrics takes) would tint the response times
 * of a service that is otherwise quiet.
 */
@Configuration
public class MetricsConfig {

    @Bean
    MeterFilter ignoreActuatorRequests() {
        return MeterFilter.deny(id -> "http.server.requests".equals(id.getName())
                && id.getTag("uri") != null && id.getTag("uri").startsWith("/actuator"));
    }
}
