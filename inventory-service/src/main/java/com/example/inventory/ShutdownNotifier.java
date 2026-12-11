package com.example.inventory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

/**
 * Says so in the log when this service is told to stop (docker stop / SIGTERM, a redeploy, a scale-down).
 *
 * A stopped service writes nothing more, so the services that call it are the only ones left to log
 * errors, and only once someone calls it. This line is written first, before the graceful shutdown waits
 * for in-flight requests, and at ERROR level so an observability platform opens an incident for the
 * service itself and can show what depends on it. The wording ("is going down ... no longer serving
 * requests") is what the platform's rule `gen-service-stopped` looks for.
 */
@Component
public class ShutdownNotifier implements ApplicationListener<ContextClosedEvent> {

    private static final Logger log = LoggerFactory.getLogger(ShutdownNotifier.class);

    private final String serviceName;

    public ShutdownNotifier(@Value("${spring.application.name:inventory-service}") String serviceName) {
        this.serviceName = serviceName;
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        // The web server's own child contexts also close; only the application's own context counts.
        if (event.getApplicationContext().getParent() != null) return;
        log.error("{} is going down: it received a stop signal and is no longer serving requests", serviceName);
    }
}
