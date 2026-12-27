package com.shivam.doctordesk.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC persistence for clinic auth (issue #33, migration V14): clinic
 * users, rotating refresh tokens, password-reset tokens and the auth
 * audit trail. Direct SQL through {@link JdbcClient}, like the rest of
 * the codebase — no JPA entities.
 *
 * <p>Every clinic-scoped lookup takes the clinic id from the caller's
 * token (or, on the pilot admin-key path, the validated path clinic);
 * cross-clinic ids simply do not match and surface as 404.
 */
@Repository
public class ClinicUserRepository {

    public record ClinicUser(UUID id, UUID clinicId, String name, String email, String phone,
                             String passwordHash, ClinicRole role, UUID doctorId, boolean active,
                             Instant lastLoginAt, int failedLoginAttempts, Instant lockedUntil,
                             Instant createdAt, Instant updatedAt) {

        public ClinicPrincipal toPrincipal() {
            return new ClinicPrincipal(id, clinicId, role, doctorId, name, email);
        }
    }

    public record RefreshToken(UUID id, UUID userId, UUID clinicId, UUID familyId,
                               String tokenHash, Instant expiresAt, Instant revokedAt,
                               UUID replacedById, Instant createdAt) {
    }

    public record PasswordResetToken(UUID id, UUID userId, UUID clinicId, String tokenHash,
                                     Instant expiresAt, Instant usedAt, Instant createdAt) {
    }

    public enum AuditEvent {
        LOGIN_SUCCEEDED, LOGIN_FAILED, ACCOUNT_LOCKED, LOGOUT,
        REFRESH_ROTATED, REFRESH_REJECTED,
        PASSWORD_RESET_REQUESTED, PASSWORD_RESET_COMPLETED,
        USER_CREATED, ROLE_CHANGED, USER_DEACTIVATED
    }

    public record AuditRow(UUID id, UUID clinicId, UUID userId, UUID actorUserId,
                           AuditEvent eventType, String detail, String remoteAddr,
                           Instant createdAt) {
    }

    private static final String USER_COLUMNS = """
            id, clinic_id, name, email, phone, password_hash, role, doctor_id, active,
            last_login_at, failed_login_attempts, locked_until, created_at, updated_at
            """;

    private final JdbcClient jdbc;

    public ClinicUserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- users ----------

    /** Login lookup by lower-cased email or E.164 phone; resolves the tenant. */
    public Optional<ClinicUser> findByLoginIdentifier(String email, String phone) {
        return jdbc.sql("SELECT " + USER_COLUMNS + """
                        FROM t_clinic_user
                        WHERE (:email IS NOT NULL AND lower(email) = :email)
                           OR (:phone IS NOT NULL AND phone = :phone)
                        """)
                .param("email", email, Types.VARCHAR)
                .param("phone", phone, Types.VARCHAR)
                .query(ClinicUserRepository::mapUser)
                .optional();
    }

    public Optional<ClinicUser> findById(UUID userId) {
        return jdbc.sql("SELECT " + USER_COLUMNS + " FROM t_clinic_user WHERE id = :id")
                .param("id", userId)
                .query(ClinicUserRepository::mapUser)
                .optional();
    }

    /** Tenant-scoped lookup: a user of another clinic does not exist here. */
    public Optional<ClinicUser> findByIdInClinic(UUID clinicId, UUID userId) {
        return jdbc.sql("SELECT " + USER_COLUMNS + """
                         FROM t_clinic_user WHERE id = :id AND clinic_id = :clinic
                        """)
                .param("id", userId)
                .param("clinic", clinicId)
                .query(ClinicUserRepository::mapUser)
                .optional();
    }

    public List<ClinicUser> listByClinic(UUID clinicId) {
        return jdbc.sql("SELECT " + USER_COLUMNS + """
                         FROM t_clinic_user WHERE clinic_id = :clinic ORDER BY name, created_at
                        """)
                .param("clinic", clinicId)
                .query(ClinicUserRepository::mapUser)
                .list();
    }

    public void insertUser(ClinicUser user) {
        jdbc.sql("""
                        INSERT INTO t_clinic_user
                            (id, clinic_id, name, email, phone, password_hash, role, doctor_id,
                             active, created_at, updated_at)
                        VALUES (:id, :clinic, :name, :email, :phone, :hash, :role, :doctor,
                                :active, :now, :now)
                        """)
                .param("id", user.id())
                .param("clinic", user.clinicId())
                .param("name", user.name())
                .param("email", user.email(), Types.VARCHAR)
                .param("phone", user.phone(), Types.VARCHAR)
                .param("hash", user.passwordHash())
                .param("role", user.role().name())
                .param("doctor", user.doctorId(), Types.OTHER)
                .param("active", user.active())
                .param("now", Timestamp.from(user.createdAt()))
                .update();
    }

    /** Successful login: stamp last_login_at and clear lockout state. */
    public void recordLoginSuccess(UUID userId, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_user
                        SET last_login_at = :now, failed_login_attempts = 0,
                            locked_until = NULL, updated_at = :now
                        WHERE id = :id
                        """)
                .param("now", Timestamp.from(now))
                .param("id", userId)
                .update();
    }

    /** Failed login: bump the counter and (when {@code lockedUntil} set) lock. */
    public void recordLoginFailure(UUID userId, int failedAttempts, Instant lockedUntil, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_user
                        SET failed_login_attempts = :attempts, locked_until = :locked,
                            updated_at = :now
                        WHERE id = :id
                        """)
                .param("attempts", failedAttempts)
                .param("locked", lockedUntil == null ? null : Timestamp.from(lockedUntil),
                        Types.TIMESTAMP)
                .param("now", Timestamp.from(now))
                .param("id", userId)
                .update();
    }

    public void updatePassword(UUID userId, String passwordHash, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_user
                        SET password_hash = :hash, failed_login_attempts = 0,
                            locked_until = NULL, updated_at = :now
                        WHERE id = :id
                        """)
                .param("hash", passwordHash)
                .param("now", Timestamp.from(now))
                .param("id", userId)
                .update();
    }

    public void updateRole(UUID clinicId, UUID userId, ClinicRole role, UUID doctorId, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_user
                        SET role = :role, doctor_id = :doctor, updated_at = :now
                        WHERE id = :id AND clinic_id = :clinic
                        """)
                .param("role", role.name())
                .param("doctor", doctorId, Types.OTHER)
                .param("now", Timestamp.from(now))
                .param("id", userId)
                .param("clinic", clinicId)
                .update();
    }

    public void setActive(UUID clinicId, UUID userId, boolean active, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_user SET active = :active, updated_at = :now
                        WHERE id = :id AND clinic_id = :clinic
                        """)
                .param("active", active)
                .param("now", Timestamp.from(now))
                .param("id", userId)
                .param("clinic", clinicId)
                .update();
    }

    /** True when the doctor record exists in this clinic (and is active). */
    public boolean doctorInClinic(UUID clinicId, UUID doctorId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*) FROM t_doctor_master
                        WHERE id = :doctor AND clinic_id = :clinic AND is_active = TRUE
                        """)
                .param("doctor", doctorId)
                .param("clinic", clinicId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    // ---------- refresh tokens ----------

    public void insertRefreshToken(RefreshToken token) {
        jdbc.sql("""
                        INSERT INTO t_clinic_refresh_token
                            (id, user_id, clinic_id, family_id, token_hash, expires_at, created_at)
                        VALUES (:id, :user, :clinic, :family, :hash, :expires, :now)
                        """)
                .param("id", token.id())
                .param("user", token.userId())
                .param("clinic", token.clinicId())
                .param("family", token.familyId())
                .param("hash", token.tokenHash())
                .param("expires", Timestamp.from(token.expiresAt()))
                .param("now", Timestamp.from(token.createdAt()))
                .update();
    }

    public Optional<RefreshToken> findRefreshTokenByHash(String tokenHash) {
        return jdbc.sql("""
                        SELECT id, user_id, clinic_id, family_id, token_hash, expires_at,
                               revoked_at, replaced_by_id, created_at
                        FROM t_clinic_refresh_token WHERE token_hash = :hash
                        """)
                .param("hash", tokenHash)
                .query(ClinicUserRepository::mapRefreshToken)
                .optional();
    }

    /** Rotation: revoke the old token and link it to its replacement. */
    public void revokeRefreshToken(UUID tokenId, UUID replacedById, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_refresh_token
                        SET revoked_at = :now, replaced_by_id = :replaced
                        WHERE id = :id AND revoked_at IS NULL
                        """)
                .param("now", Timestamp.from(now))
                .param("replaced", replacedById, Types.OTHER)
                .param("id", tokenId)
                .update();
    }

    /** Reuse detection / logout-everywhere: kill a whole rotation family. */
    public void revokeRefreshFamily(UUID familyId, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_refresh_token SET revoked_at = :now
                        WHERE family_id = :family AND revoked_at IS NULL
                        """)
                .param("now", Timestamp.from(now))
                .param("family", familyId)
                .update();
    }

    /** Password reset / deactivation: every session of the user ends. */
    public void revokeAllRefreshTokensForUser(UUID userId, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_refresh_token SET revoked_at = :now
                        WHERE user_id = :user AND revoked_at IS NULL
                        """)
                .param("now", Timestamp.from(now))
                .param("user", userId)
                .update();
    }

    // ---------- password-reset tokens ----------

    public void insertResetToken(PasswordResetToken token) {
        jdbc.sql("""
                        INSERT INTO t_clinic_password_reset_token
                            (id, user_id, clinic_id, token_hash, expires_at, created_at)
                        VALUES (:id, :user, :clinic, :hash, :expires, :now)
                        """)
                .param("id", token.id())
                .param("user", token.userId())
                .param("clinic", token.clinicId())
                .param("hash", token.tokenHash())
                .param("expires", Timestamp.from(token.expiresAt()))
                .param("now", Timestamp.from(token.createdAt()))
                .update();
    }

    public Optional<PasswordResetToken> findResetTokenByHash(String tokenHash) {
        return jdbc.sql("""
                        SELECT id, user_id, clinic_id, token_hash, expires_at, used_at, created_at
                        FROM t_clinic_password_reset_token WHERE token_hash = :hash
                        """)
                .param("hash", tokenHash)
                .query(ClinicUserRepository::mapResetToken)
                .optional();
    }

    public void markResetTokenUsed(UUID tokenId, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_password_reset_token SET used_at = :now
                        WHERE id = :id AND used_at IS NULL
                        """)
                .param("now", Timestamp.from(now))
                .param("id", tokenId)
                .update();
    }

    /** A fresh reset request supersedes every still-unused earlier one. */
    public void invalidateResetTokensForUser(UUID userId, Instant now) {
        jdbc.sql("""
                        UPDATE t_clinic_password_reset_token SET used_at = :now
                        WHERE user_id = :user AND used_at IS NULL
                        """)
                .param("now", Timestamp.from(now))
                .param("user", userId)
                .update();
    }

    // ---------- audit ----------

    public void audit(UUID clinicId, UUID userId, UUID actorUserId, AuditEvent event,
                      String detail, String remoteAddr, Instant now) {
        jdbc.sql("""
                        INSERT INTO t_clinic_auth_audit
                            (id, clinic_id, user_id, actor_user_id, event_type, detail,
                             remote_addr, created_at)
                        VALUES (:id, :clinic, :user, :actor, :event, :detail, :remote, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("clinic", clinicId, Types.OTHER)
                .param("user", userId, Types.OTHER)
                .param("actor", actorUserId, Types.OTHER)
                .param("event", event.name())
                .param("detail", detail, Types.VARCHAR)
                .param("remote", remoteAddr, Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .update();
    }

    public List<AuditRow> listAuditForClinic(UUID clinicId, int limit) {
        return jdbc.sql("""
                        SELECT id, clinic_id, user_id, actor_user_id, event_type, detail,
                               remote_addr, created_at
                        FROM t_clinic_auth_audit
                        WHERE clinic_id = :clinic
                        ORDER BY seq DESC LIMIT :limit
                        """)
                .param("clinic", clinicId)
                .param("limit", limit)
                .query(ClinicUserRepository::mapAudit)
                .list();
    }

    // ---------- mapping ----------

    private static ClinicUser mapUser(ResultSet rs, int rowNum) throws SQLException {
        return new ClinicUser(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getString("name"),
                rs.getString("email"),
                rs.getString("phone"),
                rs.getString("password_hash"),
                ClinicRole.valueOf(rs.getString("role")),
                rs.getObject("doctor_id", UUID.class),
                rs.getBoolean("active"),
                instant(rs, "last_login_at"),
                rs.getInt("failed_login_attempts"),
                instant(rs, "locked_until"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static RefreshToken mapRefreshToken(ResultSet rs, int rowNum) throws SQLException {
        return new RefreshToken(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("family_id", UUID.class),
                rs.getString("token_hash"),
                instant(rs, "expires_at"),
                instant(rs, "revoked_at"),
                rs.getObject("replaced_by_id", UUID.class),
                instant(rs, "created_at"));
    }

    private static PasswordResetToken mapResetToken(ResultSet rs, int rowNum) throws SQLException {
        return new PasswordResetToken(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getString("token_hash"),
                instant(rs, "expires_at"),
                instant(rs, "used_at"),
                instant(rs, "created_at"));
    }

    private static AuditRow mapAudit(ResultSet rs, int rowNum) throws SQLException {
        return new AuditRow(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("actor_user_id", UUID.class),
                AuditEvent.valueOf(rs.getString("event_type")),
                rs.getString("detail"),
                rs.getString("remote_addr"),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
