package com.shivam.doctordesk.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.shivam.doctordesk.booking.ScheduleGenerationProperties;
import com.shivam.doctordesk.notification.HandoffNotificationProperties;
import com.shivam.doctordesk.notification.NotificationDispatchProperties;
import com.shivam.doctordesk.notification.NotificationReminderProperties;

/**
 * Scheduling for background work (the notification outbox dispatcher,
 * issue #16, the non-responder reminder scan, issue #18, receptionist
 * handoff alert dispatch/escalation, issue #25, and automatic
 * slot-window generation from schedule templates, issue #32) and the
 * shared {@link Clock} they read, so timing is testable without
 * wall-clock sleeps.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({NotificationDispatchProperties.class, NotificationReminderProperties.class,
        HandoffNotificationProperties.class,
        ScheduleGenerationProperties.class})
public class SchedulingConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
