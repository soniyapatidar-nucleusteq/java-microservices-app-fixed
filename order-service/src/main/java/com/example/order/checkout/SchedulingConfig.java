package com.example.order.checkout;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Runs PendingCheckouts every 10 s. */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
