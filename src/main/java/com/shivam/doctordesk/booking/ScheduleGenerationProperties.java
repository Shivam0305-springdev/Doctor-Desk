package com.shivam.doctordesk.booking;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Knobs for automatic slot-window generation from doctor schedule templates
 * (issue #32), bound from {@code slot-generation.*} (see application.yaml
 * for the env vars), following the notification-properties conventions.
 *
 * <p>{@code horizonDays} is how many days ahead of the clinic-local today
 * windows are generated for: with the default 14, a run covers today through
 * today + 14. {@code enabled = false} pauses the scheduled sweep and the
 * startup backfill (template edits still reconcile immediately, and the
 * admin manual-run endpoint still works, so staff can force generation).
 */
@ConfigurationProperties("slot-generation")
public record ScheduleGenerationProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("14") int horizonDays) {

    public ScheduleGenerationProperties {
        if (horizonDays < 1 || horizonDays > 90) {
            throw new IllegalArgumentException(
                    "slot-generation.horizon-days must be between 1 and 90, was " + horizonDays);
        }
    }
}
