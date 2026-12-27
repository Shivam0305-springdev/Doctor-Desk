package com.shivam.doctordesk.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * Per-IP sliding-window rate limit on login attempts (issue #33),
 * complementing the per-account lockout in {@code t_clinic_user}: the
 * lockout stops guessing one account's password, this stops spraying
 * many accounts from one address. In-memory is deliberate for the
 * single-instance pilot; a multi-instance deployment should move this
 * to the edge / a shared store.
 */
@Component
public class LoginRateLimiter {

    private final AuthProperties properties;
    private final Clock clock;
    private final Map<String, Deque<Instant>> attemptsByKey = new ConcurrentHashMap<>();

    public LoginRateLimiter(AuthProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** Records one attempt; 429 when the window budget for {@code key} is spent. */
    public void checkAndRecord(String key) {
        String bucket = key == null || key.isBlank() ? "unknown" : key;
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(properties.loginRateLimitWindowSeconds());
        Deque<Instant> attempts = attemptsByKey.computeIfAbsent(bucket, k -> new ArrayDeque<>());
        synchronized (attempts) {
            while (!attempts.isEmpty() && attempts.peekFirst().isBefore(cutoff)) {
                attempts.pollFirst();
            }
            if (attempts.size() >= properties.loginRateLimitPerWindow()) {
                throw AuthException.tooManyRequests(
                        "Too many login attempts. Please wait and try again.");
            }
            attempts.addLast(now);
        }
        // Opportunistic cleanup so idle IPs do not accumulate forever.
        if (attemptsByKey.size() > 10_000) {
            attemptsByKey.entrySet().removeIf(entry -> {
                synchronized (entry.getValue()) {
                    return entry.getValue().isEmpty()
                            || entry.getValue().peekLast().isBefore(cutoff);
                }
            });
        }
    }
}
