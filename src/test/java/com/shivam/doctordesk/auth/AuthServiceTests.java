package com.shivam.doctordesk.auth;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import com.shivam.doctordesk.auth.AuthService.NewUser;
import com.shivam.doctordesk.auth.AuthService.TokenPair;
import com.shivam.doctordesk.auth.ClinicUserRepository.AuditEvent;
import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Clinic auth service (issue #33) against H2 (PostgreSQL mode) with the
 * real repository, BCrypt and Nimbus JWT encoder: login, lockout,
 * refresh rotation/reuse/expiry, logout, password reset, tenant
 * isolation, role denial and audit.
 */
class AuthServiceTests {

    private static final UUID CLINIC_A = UUID.randomUUID();
    private static final UUID CLINIC_B = UUID.randomUUID();
    private static final UUID DOCTOR_A = UUID.randomUUID();
    private static final UUID DOCTOR_B = UUID.randomUUID();
    private static final String SECRET = "test-secret-that-is-at-least-32-chars!!";

    static final class MutableClock extends Clock {
        private Instant now = Instant.now();

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private MutableClock clock;
    private JdbcClient jdbc;
    private ClinicUserRepository users;
    private AuthService auth;
    private AtomicReference<String> deliveredResetToken;
    private SecurityConfig securityConfig;

    private AuthProperties properties(int maxFailed, int rateLimit) {
        return new AuthProperties(SECRET, "doctor-desk", 900, 3600, 1800,
                maxFailed, 900, rateLimit, 300,
                List.of("https://doctor-desk-pi.vercel.app"), "",
                null, "", "", "", "");
    }

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:auth-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        seedClinics();
        users = new ClinicUserRepository(jdbc);
        AuthProperties properties = properties(3, 100);
        securityConfig = new SecurityConfig(properties);
        deliveredResetToken = new AtomicReference<>();
        auth = new AuthService(users, new BCryptPasswordEncoder(4),
                securityConfig.jwtEncoder(securityConfig.jwtSecretKey()), properties,
                new LoginRateLimiter(properties, clock),
                (user, rawToken, tokenId) -> deliveredResetToken.set(rawToken),
                clock);
    }

    private void createSchema() {
        jdbc.sql("""
                CREATE TABLE t_clinic_master (id UUID PRIMARY KEY, name VARCHAR(150),
                    wa_phone_number_id VARCHAR(64), wa_display_phone VARCHAR(20),
                    timezone VARCHAR(50), slot_duration_mins INT, is_active BOOLEAN)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_master (id UUID PRIMARY KEY, clinic_id UUID,
                    name VARCHAR(150), specialization VARCHAR(100), is_active BOOLEAN)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_clinic_user (id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    name VARCHAR(150) NOT NULL, email VARCHAR(254), phone VARCHAR(20),
                    password_hash VARCHAR(100) NOT NULL, role VARCHAR(20) NOT NULL,
                    doctor_id UUID, active BOOLEAN NOT NULL DEFAULT TRUE,
                    last_login_at TIMESTAMP, failed_login_attempts INT NOT NULL DEFAULT 0,
                    locked_until TIMESTAMP, created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    CONSTRAINT uq_email UNIQUE (email), CONSTRAINT uq_phone UNIQUE (phone))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_clinic_refresh_token (id UUID PRIMARY KEY, user_id UUID NOT NULL,
                    clinic_id UUID NOT NULL, family_id UUID NOT NULL,
                    token_hash VARCHAR(64) NOT NULL UNIQUE, expires_at TIMESTAMP NOT NULL,
                    revoked_at TIMESTAMP, replaced_by_id UUID, created_at TIMESTAMP NOT NULL)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_clinic_password_reset_token (id UUID PRIMARY KEY,
                    user_id UUID NOT NULL, clinic_id UUID NOT NULL,
                    token_hash VARCHAR(64) NOT NULL UNIQUE, expires_at TIMESTAMP NOT NULL,
                    used_at TIMESTAMP, created_at TIMESTAMP NOT NULL)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_clinic_auth_audit (id UUID PRIMARY KEY,
                    seq BIGINT GENERATED ALWAYS AS IDENTITY, clinic_id UUID, user_id UUID,
                    actor_user_id UUID, event_type VARCHAR(40) NOT NULL, detail VARCHAR(200),
                    remote_addr VARCHAR(64), created_at TIMESTAMP NOT NULL)
                """).update();
    }

    private void seedClinics() {
        for (UUID clinic : List.of(CLINIC_A, CLINIC_B)) {
            jdbc.sql("INSERT INTO t_clinic_master VALUES (:id, 'Clinic', :pn, '+919800000000',"
                            + " 'Asia/Kolkata', 15, TRUE)")
                    .param("id", clinic).param("pn", "pn-" + clinic).update();
        }
        jdbc.sql("INSERT INTO t_doctor_master VALUES (:id, :clinic, 'Dr A', 'GP', TRUE)")
                .param("id", DOCTOR_A).param("clinic", CLINIC_A).update();
        jdbc.sql("INSERT INTO t_doctor_master VALUES (:id, :clinic, 'Dr B', 'GP', TRUE)")
                .param("id", DOCTOR_B).param("clinic", CLINIC_B).update();
    }

    private ClinicUser createAdmin() {
        return auth.createUserInClinic(CLINIC_A, null, new NewUser(
                "Admin A", "Admin@Clinic.example", "+919876543210",
                "correct-password", ClinicRole.ADMIN, null));
    }

    private ClinicPrincipal adminPrincipal(ClinicUser admin) {
        return admin.toPrincipal();
    }

    private List<AuditEvent> auditEvents(UUID clinicId) {
        return users.listAuditForClinic(clinicId, 100).stream()
                .map(ClinicUserRepository.AuditRow::eventType).toList();
    }

    // ---------- login ----------

    @Test
    void loginByEmailIssuesJwtWithTenantClaimsAndStoresOnlyHashes() {
        ClinicUser admin = createAdmin();
        assertThat(admin.email()).isEqualTo("admin@clinic.example");
        assertThat(admin.passwordHash()).startsWith("$2").doesNotContain("correct-password");

        TokenPair pair = auth.login("admin@clinic.example", "correct-password", "1.2.3.4");

        Jwt jwt = NimbusJwtDecoder.withSecretKey(securityConfig.jwtSecretKey())
                .macAlgorithm(MacAlgorithm.HS256).build().decode(pair.accessToken());
        assertThat(jwt.getSubject()).isEqualTo(admin.id().toString());
        assertThat(jwt.getClaimAsString("clinic_id")).isEqualTo(CLINIC_A.toString());
        assertThat(jwt.getClaimAsString("role")).isEqualTo("ADMIN");
        assertThat(pair.accessTokenExpiresInSeconds()).isEqualTo(900);
        // Refresh token is stored only as its SHA-256 hash.
        String storedHash = jdbc.sql("SELECT token_hash FROM t_clinic_refresh_token")
                .query(String.class).single();
        assertThat(storedHash).isNotEqualTo(pair.refreshToken()).hasSize(64);
        assertThat(users.findById(admin.id()).orElseThrow().lastLoginAt()).isNotNull();
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.LOGIN_SUCCEEDED,
                AuditEvent.USER_CREATED);
    }

    @Test
    void loginByPhoneResolvesTenant() {
        createAdmin();
        TokenPair pair = auth.login("9876543210", "correct-password", "1.2.3.4");
        assertThat(pair.user().clinicId()).isEqualTo(CLINIC_A);
    }

    @Test
    void wrongPasswordUnknownAndInactiveAreGeneric401() {
        ClinicUser admin = createAdmin();
        assertThatThrownBy(() -> auth.login("admin@clinic.example", "wrong-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .hasMessageContaining("Invalid email/phone or password");
        assertThatThrownBy(() -> auth.login("nobody@clinic.example", "whatever-123", "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .hasMessageContaining("Invalid email/phone or password");
        assertThatThrownBy(() -> auth.login("", "whatever-123", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        users.setActive(CLINIC_A, admin.id(), false, clock.instant());
        assertThatThrownBy(() -> auth.login("admin@clinic.example", "correct-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .hasMessageContaining("Invalid email/phone or password");
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.LOGIN_FAILED);
    }

    @Test
    void lockoutAfterMaxFailuresThenRecoversAfterLockoutWindow() {
        createAdmin();
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> auth.login("admin@clinic.example", "wrong-password", "1.1.1.1"))
                    .isInstanceOf(AuthException.class)
                    .extracting(e -> ((AuthException) e).status().value()).isEqualTo(401);
        }
        // Third failure (max = 3) locks the account.
        assertThatThrownBy(() -> auth.login("admin@clinic.example", "wrong-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(423);
        // Even the correct password is refused while locked.
        assertThatThrownBy(() -> auth.login("admin@clinic.example", "correct-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(423);
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.ACCOUNT_LOCKED);

        clock.advanceSeconds(901);
        assertThat(auth.login("admin@clinic.example", "correct-password", "1.1.1.1")
                .accessToken()).isNotBlank();
    }

    @Test
    void loginRateLimitPerIpReturns429() {
        AuthProperties strict = properties(100, 2);
        AuthService limited = new AuthService(users, new BCryptPasswordEncoder(4),
                securityConfig.jwtEncoder(securityConfig.jwtSecretKey()), strict,
                new LoginRateLimiter(strict, clock),
                (user, rawToken, tokenId) -> { }, clock);
        createAdmin();
        limited.login("admin@clinic.example", "correct-password", "9.9.9.9");
        limited.login("admin@clinic.example", "correct-password", "9.9.9.9");
        assertThatThrownBy(() -> limited.login("admin@clinic.example", "correct-password", "9.9.9.9"))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(429);
        // A different IP is unaffected; the window slides.
        limited.login("admin@clinic.example", "correct-password", "8.8.8.8");
        clock.advanceSeconds(301);
        limited.login("admin@clinic.example", "correct-password", "9.9.9.9");
    }

    // ---------- refresh / logout ----------

    @Test
    void refreshRotatesAndReuseRevokesWholeFamily() {
        createAdmin();
        TokenPair first = auth.login("admin@clinic.example", "correct-password", "1.1.1.1");
        TokenPair second = auth.refresh(first.refreshToken(), "1.1.1.1");
        assertThat(second.refreshToken()).isNotEqualTo(first.refreshToken());
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.REFRESH_ROTATED);

        // Reusing the rotated-out token = theft: family revoked, so the
        // current token dies too.
        assertThatThrownBy(() -> auth.refresh(first.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(401);
        assertThatThrownBy(() -> auth.refresh(second.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.REFRESH_REJECTED);
    }

    @Test
    void expiredAndUnknownRefreshTokensCannotMintAccessTokens() {
        createAdmin();
        TokenPair pair = auth.login("admin@clinic.example", "correct-password", "1.1.1.1");
        clock.advanceSeconds(3601); // refresh TTL in test properties
        assertThatThrownBy(() -> auth.refresh(pair.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .hasMessageContaining("invalid or expired");
        assertThatThrownBy(() -> auth.refresh("not-a-real-token", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> auth.refresh("", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
    }

    @Test
    void logoutRevokesRefreshTokenAndIsIdempotent() {
        createAdmin();
        TokenPair pair = auth.login("admin@clinic.example", "correct-password", "1.1.1.1");
        auth.logout(pair.refreshToken(), "1.1.1.1");
        assertThatThrownBy(() -> auth.refresh(pair.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        auth.logout(pair.refreshToken(), "1.1.1.1");
        auth.logout("unknown-token", "1.1.1.1");
        auth.logout(null, "1.1.1.1");
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.LOGOUT);
    }

    @Test
    void refreshForDeactivatedUserIsRejectedAndFamilyRevoked() {
        ClinicUser admin = createAdmin();
        TokenPair pair = auth.login("admin@clinic.example", "correct-password", "1.1.1.1");
        users.setActive(CLINIC_A, admin.id(), false, clock.instant());
        assertThatThrownBy(() -> auth.refresh(pair.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class);
    }

    // ---------- password reset ----------

    @Test
    void passwordResetFlowRevokesSessionsAndIsSingleUse() {
        createAdmin();
        TokenPair pair = auth.login("admin@clinic.example", "correct-password", "1.1.1.1");

        auth.requestPasswordReset("admin@clinic.example", "1.1.1.1");
        String rawToken = deliveredResetToken.get();
        assertThat(rawToken).isNotBlank();
        String storedHash = jdbc.sql("SELECT token_hash FROM t_clinic_password_reset_token")
                .query(String.class).single();
        assertThat(storedHash).isNotEqualTo(rawToken).hasSize(64);

        auth.resetPassword(rawToken, "brand-new-password", "1.1.1.1");
        // Old sessions and old password are dead; new password works.
        assertThatThrownBy(() -> auth.refresh(pair.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> auth.login("admin@clinic.example", "correct-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThat(auth.login("admin@clinic.example", "brand-new-password", "1.1.1.1")
                .accessToken()).isNotBlank();
        // Single use.
        assertThatThrownBy(() -> auth.resetPassword(rawToken, "another-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.PASSWORD_RESET_REQUESTED,
                AuditEvent.PASSWORD_RESET_COMPLETED);
    }

    @Test
    void passwordResetUnknownIdentifierIsGenericAndExpiredTokenFails() {
        createAdmin();
        deliveredResetToken.set(null);
        auth.requestPasswordReset("ghost@clinic.example", "1.1.1.1");
        assertThat(deliveredResetToken.get()).isNull();

        auth.requestPasswordReset("admin@clinic.example", "1.1.1.1");
        String rawToken = deliveredResetToken.get();
        clock.advanceSeconds(1801); // reset TTL
        assertThatThrownBy(() -> auth.resetPassword(rawToken, "brand-new-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class)
                .hasMessageContaining("invalid or expired");
        assertThatThrownBy(() -> auth.resetPassword("bogus", "brand-new-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
    }

    @Test
    void newResetRequestSupersedesEarlierToken() {
        createAdmin();
        auth.requestPasswordReset("admin@clinic.example", "1.1.1.1");
        String first = deliveredResetToken.get();
        auth.requestPasswordReset("admin@clinic.example", "1.1.1.1");
        String second = deliveredResetToken.get();
        assertThat(second).isNotEqualTo(first);
        assertThatThrownBy(() -> auth.resetPassword(first, "brand-new-password", "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        auth.resetPassword(second, "brand-new-password", "1.1.1.1");
    }

    // ---------- user management / tenant isolation / roles ----------

    @Test
    void receptionCannotManageUsersAndCrossClinicUserIs404() {
        ClinicUser admin = createAdmin();
        ClinicUser reception = auth.createUser(adminPrincipal(admin), new NewUser(
                "Reception", "reception@clinic.example", null, "reception-pass",
                ClinicRole.RECEPTION, null));
        ClinicUser otherClinicUser = auth.createUserInClinic(CLINIC_B, null, new NewUser(
                "Admin B", "admin@b.example", null, "correct-password",
                ClinicRole.ADMIN, null));

        ClinicPrincipal receptionPrincipal = reception.toPrincipal();
        assertThatThrownBy(() -> auth.createUser(receptionPrincipal, new NewUser(
                "X", "x@clinic.example", null, "password-123", ClinicRole.RECEPTION, null)))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(403);
        assertThatThrownBy(() -> auth.listUsers(receptionPrincipal))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> auth.changeRole(receptionPrincipal, reception.id(),
                ClinicRole.ADMIN, null))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> auth.deactivateUser(receptionPrincipal, admin.id()))
                .isInstanceOf(AuthException.class);

        // Tenant isolation: clinic A's admin cannot see/touch clinic B's user.
        assertThatThrownBy(() -> auth.getUser(adminPrincipal(admin), otherClinicUser.id()))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(404);
        assertThatThrownBy(() -> auth.changeRole(adminPrincipal(admin), otherClinicUser.id(),
                ClinicRole.RECEPTION, null))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(404);
        assertThat(auth.listUsers(adminPrincipal(admin)))
                .extracting(ClinicUser::email)
                .containsExactlyInAnyOrder("admin@clinic.example", "reception@clinic.example");
    }

    @Test
    void doctorUserMustLinkDoctorOfSameClinic() {
        ClinicUser admin = createAdmin();
        ClinicUser doctor = auth.createUser(adminPrincipal(admin), new NewUser(
                "Dr A", "dra@clinic.example", null, "doctor-password",
                ClinicRole.DOCTOR, DOCTOR_A));
        assertThat(doctor.doctorId()).isEqualTo(DOCTOR_A);

        assertThatThrownBy(() -> auth.createUser(adminPrincipal(admin), new NewUser(
                "Dr NoLink", "dr2@clinic.example", null, "doctor-password",
                ClinicRole.DOCTOR, null)))
                .isInstanceOf(IllegalArgumentException.class);
        // Doctor of another clinic: 404, not a cross-tenant link.
        assertThatThrownBy(() -> auth.createUser(adminPrincipal(admin), new NewUser(
                "Dr B", "drb@clinic.example", null, "doctor-password",
                ClinicRole.DOCTOR, DOCTOR_B)))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(404);
        // Non-doctor roles never carry a doctor link.
        ClinicUser reception = auth.createUser(adminPrincipal(admin), new NewUser(
                "Rec", "rec@clinic.example", null, "reception-pass",
                ClinicRole.RECEPTION, DOCTOR_A));
        assertThat(reception.doctorId()).isNull();
    }

    @Test
    void duplicateLoginIdentifierConflictsAndValidationFails() {
        ClinicUser admin = createAdmin();
        assertThatThrownBy(() -> auth.createUser(adminPrincipal(admin), new NewUser(
                "Copy", "admin@clinic.example", null, "password-123",
                ClinicRole.RECEPTION, null)))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(409);
        assertThatThrownBy(() -> auth.createUser(adminPrincipal(admin), new NewUser(
                "NoId", null, null, "password-123", ClinicRole.RECEPTION, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> auth.createUser(adminPrincipal(admin), new NewUser(
                "Short", "short@clinic.example", null, "short", ClinicRole.RECEPTION, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> auth.createUser(adminPrincipal(admin), new NewUser(
                "BadEmail", "not-an-email", null, "password-123", ClinicRole.RECEPTION, null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roleChangeAndDeactivationAuditAndRevokeSessions() {
        ClinicUser admin = createAdmin();
        ClinicUser reception = auth.createUser(adminPrincipal(admin), new NewUser(
                "Reception", "reception@clinic.example", null, "reception-pass",
                ClinicRole.RECEPTION, null));
        TokenPair pair = auth.login("reception@clinic.example", "reception-pass", "1.1.1.1");

        ClinicUser promoted = auth.changeRole(adminPrincipal(admin), reception.id(),
                ClinicRole.DOCTOR, DOCTOR_A);
        assertThat(promoted.role()).isEqualTo(ClinicRole.DOCTOR);
        assertThat(promoted.doctorId()).isEqualTo(DOCTOR_A);
        // Old-role session cannot refresh into a fresh token.
        assertThatThrownBy(() -> auth.refresh(pair.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.ROLE_CHANGED);

        TokenPair doctorPair = auth.login("reception@clinic.example", "reception-pass", "1.1.1.1");
        ClinicUser deactivated = auth.deactivateUser(adminPrincipal(admin), reception.id());
        assertThat(deactivated.active()).isFalse();
        assertThatThrownBy(() -> auth.refresh(doctorPair.refreshToken(), "1.1.1.1"))
                .isInstanceOf(AuthException.class);
        assertThat(auditEvents(CLINIC_A)).contains(AuditEvent.USER_DEACTIVATED);

        assertThatThrownBy(() -> auth.deactivateUser(adminPrincipal(admin), admin.id()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void principalGuardsEnforceRoleTenantAndDoctorScope() {
        ClinicPrincipal doctor = new ClinicPrincipal(UUID.randomUUID(), CLINIC_A,
                ClinicRole.DOCTOR, DOCTOR_A, "Dr A", null);
        doctor.assertCanManageDoctor(DOCTOR_A);
        assertThatThrownBy(() -> doctor.assertCanManageDoctor(DOCTOR_B))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(403);
        doctor.assertSameClinic(CLINIC_A);
        assertThatThrownBy(() -> doctor.assertSameClinic(CLINIC_B))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(404);
        assertThatThrownBy(() -> doctor.requireRole(ClinicRole.ADMIN))
                .isInstanceOf(AuthException.class);
        ClinicPrincipal reception = new ClinicPrincipal(UUID.randomUUID(), CLINIC_A,
                ClinicRole.RECEPTION, null, "Rec", null);
        reception.assertCanManageDoctor(DOCTOR_B);
        assertThat(ClinicRole.ADMIN.authority()).isEqualTo("ROLE_ADMIN");
    }

    @Test
    void authPropertiesValidation() {
        assertThatThrownBy(() -> new AuthProperties("short", "doctor-desk", 900, 3600, 1800,
                5, 900, 20, 300, List.of(), "", null, "", "", "", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthProperties(SECRET, "doctor-desk", 0, 3600, 1800,
                5, 900, 20, 300, List.of(), "", null, "", "", "", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties(5, 20).bootstrapConfigured()).isFalse();
    }
}
