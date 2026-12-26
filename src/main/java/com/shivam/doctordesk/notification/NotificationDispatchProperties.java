package com.shivam.doctordesk.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Rate-limit and retry knobs for outbox dispatch (issue #16), bound from
 * {@code notifications.dispatch.*} (see application.yaml for the env vars).
 * Defaults keep a bulk unavailability notice well under Meta's messaging
 * throughput: at most {@code batchSize} claims per poll, paced to
 * {@code sendsPerSecond}, with exponential-backoff retries up to
 * {@code maxAttempts} before a notice is recorded {@code FAILED} for manual
 * follow-up.
 */
@ConfigurationProperties("notifications.dispatch")
public record NotificationDispatchProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("20") int batchSize,
        @DefaultValue("5") double sendsPerSecond,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("30") long retryBaseDelaySeconds,
        @DefaultValue("1800") long retryMaxDelaySeconds,
        @DefaultValue("300") long staleClaimSeconds) {

    public NotificationDispatchProperties {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("notifications.dispatch.batch-size must be > 0");
        }
        if (!(sendsPerSecond > 0)) {
            throw new IllegalArgumentException("notifications.dispatch.sends-per-second must be > 0");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("notifications.dispatch.max-attempts must be > 0");
        }
        if (retryBaseDelaySeconds < 0 || retryMaxDelaySeconds < retryBaseDelaySeconds) {
            throw new IllegalArgumentException(
                    "notifications.dispatch retry delays must satisfy 0 <= base <= max");
        }
        if (staleClaimSeconds <= 0) {
            throw new IllegalArgumentException("notifications.dispatch.stale-claim-seconds must be > 0");
        }
    }

    /** Minimum pause between two sends in one batch, from the per-second rate. */
    public long sendIntervalMillis() {
        return Math.max(0L, Math.round(1000.0 / sendsPerSecond));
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
