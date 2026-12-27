package com.shivam.doctordesk.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Dispatch knobs for receptionist handoff alerts (issue #25), bound from
 * {@code notifications.handoff.*} (see application.yaml for the env vars),
 * following the {@link NotificationDispatchProperties} conventions. The
 * initial alert is dispatched immediately after the handoff transaction
 * commits; this poll is the backstop that also delivers retries and
 * escalations. The per-clinic escalation delay itself is clinic config
 * ({@code t_clinic_master.handoff_escalation_minutes}, pilot default
 * 15 minutes), not an env var, so each clinic can tune it via the admin API.
 */
@ConfigurationProperties("notifications.handoff")
public record HandoffNotificationProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("20") int batchSize,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("60") long retryBaseDelaySeconds,
        @DefaultValue("900") long retryMaxDelaySeconds,
        @DefaultValue("300") long staleClaimSeconds) {

    public HandoffNotificationProperties {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("notifications.handoff.batch-size must be > 0");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("notifications.handoff.max-attempts must be > 0");
        }
        if (retryBaseDelaySeconds < 0 || retryMaxDelaySeconds < retryBaseDelaySeconds) {
            throw new IllegalArgumentException(
                    "notifications.handoff retry delays must satisfy 0 <= base <= max");
        }
        if (staleClaimSeconds <= 0) {
            throw new IllegalArgumentException("notifications.handoff.stale-claim-seconds must be > 0");
        }
    }

    /** Backoff before the next attempt after {@code attempts} failed attempts (1-based). */
    public long retryDelaySeconds(int attempts) {
        long delay = retryBaseDelaySeconds;
        for (int i = 1; i < attempts && delay < retryMaxDelaySeconds; i++) {
            delay = Math.min(retryMaxDelaySeconds, delay * 2);
        }
        return Math.min(delay, retryMaxDelaySeconds);
    }
}
