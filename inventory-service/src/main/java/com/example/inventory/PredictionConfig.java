package com.example.inventory;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the "Prediction scenarios" card: its state, and the filter that applies it to stock and item calls. */
@Configuration
public class PredictionConfig {

    @Bean
    PredictionScenario predictionScenario() {
        return new PredictionScenario();
    }

    @Bean
    FilterRegistrationBean<PredictionFilter> predictionFilter(PredictionScenario scenario) {
        FilterRegistrationBean<PredictionFilter> bean = new FilterRegistrationBean<>(new PredictionFilter(scenario));
        bean.addUrlPatterns("/api/stock/*", "/api/items", "/api/items/*");
        bean.setName("predictionFilter");
        return bean;
    }
}
