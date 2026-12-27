package com.shivam.doctordesk.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.auth.ClinicUserRepository.AuditEvent;
import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;
import com.shivam.doctordesk.auth.ClinicUserRepository.PasswordResetToken;
import com.shivam.doctordesk.auth.ClinicUserRepository.RefreshToken;
import com.shivam.doctordesk.common.Phone;

/**
 * Clinic authentication and user management (issue #33).
 *
 * <ul>
 *   <li>Login: email/phone + BCrypt password -&gt; short-lived JWT access
 *       token (claims: {@code sub}, {@code clinic_id}, {@code role},
 *       {@code doctor_id}) + opaque rotating refresh token (only its
 *       SHA-256 hash is stored). Per-account lockout plus a per-IP rate
 *       limit; failures are audited and answered generically.</li>
 *   <li>Refresh: every use rotates the token inside its family.
 *       Presenting a revoked (already-rotated / logged-out) token is
 *       treated as theft: the whole family is revoked. Expired tokens
 *       cannot mint access tokens.</li>
 *   <li>Logout revokes the presented refresh token (idempotent).</li>
 *   <li>Password reset: single-use hashed token with expiry, delivered
 *       through {@link PasswordResetDelivery}; completing a reset
 *       revokes every refresh token of the user. Requests always answer
 *       generically so account existence is not leaked.</li>
 *   <li>User management is ADMIN-only and tenant-scoped: the clinic id
 *       comes from the actor's token (or, for the pilot bootstrap path,
 *       the admin-key-validated path clinic) — never from the request
 *       body. Role changes and deactivation are audited; deactivation
 *       and role change revoke the target's refresh tokens so the next
 *       access token carries the new state.</li>
 * </ul>
 */
@Service
public class AuthService {

    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);

    /** A freshly issued token pair plus the user it belongs to. */
    public record TokenPair(String accessToken, String refreshToken,
                            long accessTokenExpiresInSeconds, ClinicUser user) {
    }

    /** Create-user input; {@code clinicId} is never part of it. */
    public record NewUser(String name, String email, String phone, String password,
                          ClinicRole role, UUID doctorId) {
    }

    private final ClinicUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtEncoder jwtEncoder;
    private final AuthProperties properties;
    private final LoginRateLimiter rateLimiter;
    private final PasswordResetDelivery resetDelivery;
    private final Clock clock;
    private final String dummyPasswordHash;

    public AuthService(ClinicUserRepository users, PasswordEncoder passwordEncoder,
                       JwtEncoder jwtEncoder, AuthProperties properties,
                       LoginRateLimiter rateLimiter, PasswordResetDelivery resetDelivery,
                       Clock clock) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtEncoder = jwtEncoder;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.resetDelivery = resetDelivery;
        this.clock = clock;
        // Compared against when the login identifier is unknown, so the
        // response time does not reveal whether the account exists.
        this.dummyPasswordHash = passwordEncoder.encode("doctor-desk-dummy-password");
    }

    // ---------- login / refresh / logout ----------

    @Transactional
    public TokenPair login(String identifier, String password, String remoteAddr) {
        rateLimiter.checkAndRecord(remoteAddr);
        Instant now = clock.instant();
        ClinicUser user = findByIdentifier(identifier).orElse(null);
        if (user == null) {
            passwordEncoder.matches(password == null ? "" : password, dummyPasswordHash);
            users.audit(null, null, null, AuditEvent.LOGIN_FAILED,
                    "unknown identifier", remoteAddr, now);
            throw AuthException.unauthorized("Invalid email/phone or password.");
        }
        if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
            users.audit(user.clinicId(), user.id(), null, AuditEvent.LOGIN_FAILED,
                    "account locked", remoteAddr, now);
            throw AuthException.locked(
                    "Account temporarily locked after repeated failed logins. Try again later.");
        }
        if (!user.active() || !passwordEncoder.matches(
                password == null ? "" : password, user.passwordHash())) {
            int attempts = user.failedLoginAttempts() + 1;
            boolean lock = attempts >= properties.maxFailedLoginAttempts();
            users.recordLoginFailure(user.id(), lock ? 0 : attempts,
                    lock ? now.plusSeconds(properties.lockoutSeconds()) : null, now);
            users.audit(user.clinicId(), user.id(), null, AuditEvent.LOGIN_FAILED,
                    user.active() ? "bad password" : "inactive user", remoteAddr, now);
            if (lock) {
                users.audit(user.clinicId(), user.id(), null, AuditEvent.ACCOUNT_LOCKED,
                        "failed attempts=" + attempts, remoteAddr, now);
                throw AuthException.locked(
                        "Account temporarily locked after repeated failed logins. Try again later.");
            }
            throw AuthException.unauthorized("Invalid email/phone or password.");
        }
        users.recordLoginSuccess(user.id(), now);
        users.audit(user.clinicId(), user.id(), null, AuditEvent.LOGIN_SUCCEEDED,
                null, remoteAddr, now);
        return issueTokens(user, UUID.randomUUID(), now).pair();
    }

    @Transactional
    public TokenPair refresh(String rawRefreshToken, String remoteAddr) {
        Instant now = clock.instant();
        RefreshToken token = findRefreshToken(rawRefreshToken).orElse(null);
        if (token == null) {
            users.audit(null, null, null, AuditEvent.REFRESH_REJECTED,
                    "unknown token", remoteAddr, now);
            throw AuthException.unauthorized("Refresh token is invalid or expired.");
        }
        if (token.revokedAt() != null) {
            // Reuse of an already-rotated/revoked token: assume theft and
            // kill the whole session family.
            users.revokeRefreshFamily(token.familyId(), now);
            users.audit(token.clinicId(), token.userId(), null, AuditEvent.REFRESH_REJECTED,
                    "revoked token reuse; family revoked", remoteAddr, now);
            throw AuthException.unauthorized("Refresh token is invalid or expired.");
        }
        if (!token.expiresAt().isAfter(now)) {
            users.audit(token.clinicId(), token.userId(), null, AuditEvent.REFRESH_REJECTED,
                    "expired token", remoteAddr, now);
            throw AuthException.unauthorized("Refresh token is invalid or expired.");
        }
        ClinicUser user = users.findById(token.userId())
                .filter(ClinicUser::active)
                .orElse(null);
        if (user == null) {
            users.revokeRefreshFamily(token.familyId(), now);
            users.audit(token.clinicId(), token.userId(), null, AuditEvent.REFRESH_REJECTED,
                    "inactive user", remoteAddr, now);
            throw AuthException.unauthorized("Refresh token is invalid or expired.");
        }
        IssuedTokens issued = issueTokens(user, token.familyId(), now);
        // Link the old token to its replacement and revoke it.
        users.revokeRefreshToken(token.id(), issued.refreshTokenId(), now);
        users.audit(user.clinicId(), user.id(), null, AuditEvent.REFRESH_ROTATED,
                null, remoteAddr, now);
        return issued.pair();
    }

    /** Idempotent: unknown/already-revoked tokens still succeed silently. */
    @Transactional
    public void logout(String rawRefreshToken, String remoteAddr) {
        Instant now = clock.instant();
        findRefreshToken(rawRefreshToken).ifPresent(token -> {
            if (token.revokedAt() == null) {
                users.revokeRefreshToken(token.id(), null, now);
                users.audit(token.clinicId(), token.userId(), null, AuditEvent.LOGOUT,
                        null, remoteAddr, now);
            }
        });
    }

    // ---------- password reset ----------

    /**
     * Always succeeds from the caller's point of view; a token is only
     * created and delivered when the identifier belongs to an active
     * user.
     */
    @Transactional
    public void requestPasswordReset(String identifier, String remoteAddr) {
        Instant now = clock.instant();
        findByIdentifier(identifier)
                .filter(ClinicUser::active)
                .ifPresent(user -> {
                    users.invalidateResetTokensForUser(user.id(), now);
                    String rawToken = AuthTokens.newOpaqueToken();
                    UUID tokenId = UUID.randomUUID();
                    users.insertResetToken(new PasswordResetToken(tokenId, user.id(),
                            user.clinicId(), AuthTokens.hash(rawToken),
                            now.plusSeconds(properties.passwordResetTtlSeconds()), null, now));
                    users.audit(user.clinicId(), user.id(), null,
                            AuditEvent.PASSWORD_RESET_REQUESTED, null, remoteAddr, now);
                    resetDelivery.deliver(user, rawToken, tokenId);
                });
    }

    @Transactional
    public void resetPassword(String rawToken, String newPassword, String remoteAddr) {
        Instant now = clock.instant();
        PasswordResetToken token = (rawToken == null || rawToken.isBlank()
                ? java.util.Optional.<PasswordResetToken>empty()
                : users.findResetTokenByHash(AuthTokens.hash(rawToken.trim())))
                .orElseThrow(() -> AuthException.unauthorized(
                        "Password reset token is invalid or expired."));
        if (token.usedAt() != null || !token.expiresAt().isAfter(now)) {
            throw AuthException.unauthorized("Password reset token is invalid or expired.");
        }
        ClinicUser user = users.findById(token.userId())
                .filter(ClinicUser::active)
                .orElseThrow(() -> AuthException.unauthorized(
                        "Password reset token is invalid or expired."));
        requirePasswordStrength(newPassword);
        users.markResetTokenUsed(token.id(), now);
        users.updatePassword(user.id(), passwordEncoder.encode(newPassword), now);
        users.revokeAllRefreshTokensForUser(user.id(), now);
        users.audit(user.clinicId(), user.id(), null,
                AuditEvent.PASSWORD_RESET_COMPLETED, null, remoteAddr, now);
    }

    // ---------- user management (ADMIN, tenant-scoped) ----------

    /** Portal path: an ADMIN creates a user in their own clinic. */
    @Transactional
    public ClinicUser createUser(ClinicPrincipal actor, NewUser newUser) {
        actor.requireRole(ClinicRole.ADMIN);
        return createUserInClinic(actor.clinicId(), actor.userId(), newUser);
    }

    /**
     * Pilot bootstrap path: the admin API key (or a clinic ADMIN JWT,
     * checked by the interceptor) creates the first user of a clinic.
     */
    @Transactional
    public ClinicUser createUserInClinic(UUID clinicId, UUID actorUserId, NewUser newUser) {
        Instant now = clock.instant();
        String email = normalizeEmail(newUser.email());
        String phone = normalizePhone(newUser.phone());
        if (email == null && phone == null) {
            throw new IllegalArgumentException("email or phone is required");
        }
        if (newUser.name() == null || newUser.name().isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
        requirePasswordStrength(newUser.password());
        ClinicRole role = newUser.role() == null ? ClinicRole.RECEPTION : newUser.role();
        UUID doctorId = validateDoctorLink(clinicId, role, newUser.doctorId());
        ClinicUser user = new ClinicUser(UUID.randomUUID(), clinicId, newUser.name().trim(),
                email, phone, passwordEncoder.encode(newUser.password()), role, doctorId,
                true, null, 0, null, now, now);
        try {
            users.insertUser(user);
        } catch (DataIntegrityViolationException e) {
            throw AuthException.conflict(
                    "A user with this email or phone already exists.");
        }
        users.audit(clinicId, user.id(), actorUserId, AuditEvent.USER_CREATED,
                "role=" + role, null, now);
        return user;
    }

    /** Pilot admin-key path: list one clinic's users (seed/ops view). */
    public List<ClinicUser> listUsersForAdmin(UUID clinicId) {
        return users.listByClinic(clinicId);
    }

    public List<ClinicUser> listUsers(ClinicPrincipal actor) {
        actor.requireRole(ClinicRole.ADMIN);
        return users.listByClinic(actor.clinicId());
    }

    /** Tenant-scoped read: another clinic's user id is a 404. */
    public ClinicUser getUser(ClinicPrincipal actor, UUID userId) {
        actor.requireRole(ClinicRole.ADMIN);
        return users.findByIdInClinic(actor.clinicId(), userId)
                .orElseThrow(() -> AuthException.notFound("User not found in this clinic."));
    }

    @Transactional
    public ClinicUser changeRole(ClinicPrincipal actor, UUID userId,
                                 ClinicRole newRole, UUID doctorId) {
        actor.requireRole(ClinicRole.ADMIN);
        if (newRole == null) {
            throw new IllegalArgumentException("role is required");
        }
        ClinicUser target = getUser(actor, userId);
        UUID linkedDoctor = validateDoctorLink(actor.clinicId(), newRole, doctorId);
        Instant now = clock.instant();
        users.updateRole(actor.clinicId(), userId, newRole, linkedDoctor, now);
        // Existing sessions must not keep the old role in fresh tokens.
        users.revokeAllRefreshTokensForUser(userId, now);
        users.audit(actor.clinicId(), userId, actor.userId(), AuditEvent.ROLE_CHANGED,
                target.role() + "->" + newRole, null, now);
        return users.findByIdInClinic(actor.clinicId(), userId).orElseThrow();
    }

    @Transactional
    public ClinicUser deactivateUser(ClinicPrincipal actor, UUID userId) {
        actor.requireRole(ClinicRole.ADMIN);
        if (actor.userId().equals(userId)) {
            throw new IllegalArgumentException("You cannot deactivate your own account.");
        }
        getUser(actor, userId);
        Instant now = clock.instant();
        users.setActive(actor.clinicId(), userId, false, now);
        users.revokeAllRefreshTokensForUser(userId, now);
        users.audit(actor.clinicId(), userId, actor.userId(), AuditEvent.USER_DEACTIVATED,
                null, null, now);
        return users.findByIdInClinic(actor.clinicId(), userId).orElseThrow();
    }

    // ---------- helpers ----------

    private record IssuedTokens(TokenPair pair, UUID refreshTokenId) {
    }

    private IssuedTokens issueTokens(ClinicUser user, UUID familyId, Instant now) {
        String rawRefresh = AuthTokens.newOpaqueToken();
        UUID refreshId = UUID.randomUUID();
        users.insertRefreshToken(new RefreshToken(refreshId, user.id(), user.clinicId(),
                familyId, AuthTokens.hash(rawRefresh),
                now.plusSeconds(properties.refreshTokenTtlSeconds()), null, null, now));
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .subject(user.id().toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(properties.accessTokenTtlSeconds()))
                .id(UUID.randomUUID().toString())
                .claim("clinic_id", user.clinicId().toString())
                .claim("role", user.role().name())
                .claim("name", user.name());
        if (user.doctorId() != null) {
            claims.claim("doctor_id", user.doctorId().toString());
        }
        if (user.email() != null) {
            claims.claim("email", user.email());
        }
        String accessToken = jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
        return new IssuedTokens(new TokenPair(accessToken, rawRefresh,
                properties.accessTokenTtlSeconds(), user), refreshId);
    }

    private java.util.Optional<ClinicUser> findByIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            return java.util.Optional.empty();
        }
        String trimmed = identifier.trim();
        if (trimmed.contains("@")) {
            return users.findByLoginIdentifier(trimmed.toLowerCase(Locale.ROOT), null);
        }
        try {
            return users.findByLoginIdentifier(null, normalizePhone(trimmed));
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }

    private java.util.Optional<RefreshToken> findRefreshToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return java.util.Optional.empty();
        }
        return users.findRefreshTokenByHash(AuthTokens.hash(rawToken.trim()));
    }

    private UUID validateDoctorLink(UUID clinicId, ClinicRole role, UUID doctorId) {
        if (role == ClinicRole.DOCTOR) {
            if (doctorId == null) {
                throw new IllegalArgumentException("doctorId is required for role DOCTOR");
            }
            if (!users.doctorInClinic(clinicId, doctorId)) {
                throw AuthException.notFound("Doctor not found in this clinic.");
            }
            return doctorId;
        }
        return null;
    }

    static String normalizeEmail(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (!normalized.contains("@") || normalized.length() > 254) {
            throw new IllegalArgumentException("email is not valid");
        }
        return normalized;
    }

    static String normalizePhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }
        String digits = Phone.digits(phone.trim());
        // Indian clinic staff commonly type the bare 10-digit number.
        String normalized = digits.length() == 10 ? "+91" + digits : Phone.e164(phone.trim());
        if (normalized.length() < 8 || normalized.length() > 20) {
            throw new IllegalArgumentException("phone is not valid");
        }
        return normalized;
    }

    static void requirePasswordStrength(String password) {
        if (password == null || password.length() < 8 || password.length() > 100) {
            throw new IllegalArgumentException("password must be 8-100 characters");
        }
    }
}
