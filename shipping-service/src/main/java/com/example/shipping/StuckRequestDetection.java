package com.example.shipping;

import org.apache.catalina.valves.StuckThreadDetectionValve;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Tomcat's StuckThreadDetectionValve: a request thread busy with the same request for more than 10 s is
 * logged as a WARN (logger org.apache.catalina.valves.StuckThreadDetectionValve) with its stack trace,
 * together with the number of threads that may be stuck. The service has 16 request threads.
 */
@Configuration
public class StuckRequestDetection {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> stuckThreadDetectionValve() {
        return factory -> {
            StuckThreadDetectionValve valve = new StuckThreadDetectionValve();
            valve.setThreshold(10);
            factory.addContextValves(valve);
        };
    }
}
