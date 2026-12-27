package com.shivam.doctordesk.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Reminder knobs for unavailability notices (issue #18), bound from
 * {@code notifications.reminder.*} (see application.yaml for the env vars),
 * following the {@link NotificationDispatchProperties} conventions. A
 * patient who has not rescheduled or cancelled {@code delaySeconds} after
 * the initial notice was delivered gets exactly one reminder through the
 * same outbox/dispatch path; after that they stay on the receptionist
 * follow-up list in the pending-decision state — never auto-cancelled.
 * The default delay is 3 hours (parent issue #13: "one reminder after a
 * configurable delay (default 2-3 h)").
 */
@ConfigurationProperties("notifications.reminder")
public record NotificationReminderProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10800") long delaySeconds,
        @DefaultValue("100") int batchSize) {

    public NotificationReminderProperties {
        if (delaySeconds <= 0) {
            throw new IllegalArgumentException("notifications.reminder.delay-seconds must be > 0");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("notifications.reminder.batch-size must be > 0");
        }
    }
}
