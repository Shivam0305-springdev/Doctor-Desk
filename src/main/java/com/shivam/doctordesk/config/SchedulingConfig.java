package com.shivam.doctordesk.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.shivam.doctordesk.notification.NotificationDispatchProperties;

/**
 * Scheduling for background work (currently the notification outbox
 * dispatcher, issue #16) and the shared {@link Clock} it reads, so dispatch
 * timing is testable without wall-clock sleeps.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(NotificationDispatchProperties.class)
public class SchedulingConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
