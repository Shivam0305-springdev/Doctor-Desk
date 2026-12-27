package com.shivam.doctordesk.auth;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Clinic-auth knobs (issue #33), bound from {@code auth.*} (see
 * application.yaml for the env vars).
 *
 * <p>{@code jwtSecret} signs the short-lived access tokens (HS256) and
 * must be at least 32 characters when set. When it is unset the app
 * still starts — the WhatsApp webhook pilot must not break — but tokens
 * are signed with an ephemeral per-boot key, so every restart logs the
 * portal out; production must set {@code AUTH_JWT_SECRET}.
 *
 * <p>The {@code bootstrap*} fields seed the first ADMIN user of a clinic
 * on startup when all of clinic id / identifier / password are set and
 * that login does not exist yet (see {@code AuthBootstrap}); the other
 * seed path is {@code POST /api/admin/clinics/{clinicId}/users} with
 * the pilot admin API key.
 */
@ConfigurationProperties("auth")
public record AuthProperties(
        @DefaultValue("") String jwtSecret,
        @DefaultValue("doctor-desk") String issuer,
        @DefaultValue("900") long accessTokenTtlSeconds,
        @DefaultValue("1209600") long refreshTokenTtlSeconds,
        @DefaultValue("1800") long passwordResetTtlSeconds,
        @DefaultValue("5") int maxFailedLoginAttempts,
        @DefaultValue("900") long lockoutSeconds,
        @DefaultValue("20") int loginRateLimitPerWindow,
        @DefaultValue("300") long loginRateLimitWindowSeconds,
        @DefaultValue({"https://doctor-desk-pi.vercel.app",
                "http://localhost:3000", "http://localhost:5173"})
        List<String> corsAllowedOrigins,
        @DefaultValue("") String passwordResetBaseUrl,
        UUID bootstrapClinicId,
        @DefaultValue("") String bootstrapName,
        @DefaultValue("") String bootstrapEmail,
        @DefaultValue("") String bootstrapPhone,
        @DefaultValue("") String bootstrapPassword) {

    public AuthProperties {
        if (jwtSecret != null && !jwtSecret.isBlank() && jwtSecret.length() < 32) {
            throw new IllegalArgumentException(
                    "auth.jwt-secret (AUTH_JWT_SECRET) must be at least 32 characters");
        }
        if (accessTokenTtlSeconds <= 0 || refreshTokenTtlSeconds <= 0
                || passwordResetTtlSeconds <= 0) {
            throw new IllegalArgumentException("auth token TTLs must be > 0 seconds");
        }
        if (maxFailedLoginAttempts <= 0 || lockoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "auth.max-failed-login-attempts and auth.lockout-seconds must be > 0");
        }
        if (loginRateLimitPerWindow <= 0 || loginRateLimitWindowSeconds <= 0) {
            throw new IllegalArgumentException("auth login rate-limit settings must be > 0");
        }
        corsAllowedOrigins = corsAllowedOrigins == null ? List.of() : List.copyOf(corsAllowedOrigins);
    }

    /** True when the env bootstrap admin is fully configured. */
    public boolean bootstrapConfigured() {
        return bootstrapClinicId != null
                && bootstrapPassword != null && !bootstrapPassword.isBlank()
                && ((bootstrapEmail != null && !bootstrapEmail.isBlank())
                        || (bootstrapPhone != null && !bootstrapPhone.isBlank()));
    }
}
