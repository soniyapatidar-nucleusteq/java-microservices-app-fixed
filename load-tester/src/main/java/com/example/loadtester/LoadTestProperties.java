package com.example.loadtester;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/** The services a test may call, and the limits no test may go past (application.properties). */
@ConfigurationProperties(prefix = "loadtest")
public record LoadTestProperties(
    Map<String, String> services,
    int maxThreads,
    int maxDurationMinutes,
    int maxRequestsPerSecond,
    int maxTimeoutMs) {

    public LoadTestProperties {
        services = services == null ? Map.of() : new LinkedHashMap<>(services);
        maxThreads = Math.max(1, maxThreads);
        maxDurationMinutes = Math.max(1, maxDurationMinutes);
        maxRequestsPerSecond = Math.max(0, maxRequestsPerSecond);
        maxTimeoutMs = Math.max(100, maxTimeoutMs);
    }
}
