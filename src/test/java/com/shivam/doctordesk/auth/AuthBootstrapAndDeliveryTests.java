package com.shivam.doctordesk.auth;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.shivam.doctordesk.auth.AuthService.NewUser;
import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Bootstrap seeding, WhatsApp password-reset delivery and the auth DDL (V1 baseline per #59)
 * migration shape (issue #33).
 */
class AuthBootstrapAndDeliveryTests {

    private static final UUID CLINIC = UUID.randomUUID();

    private AuthProperties properties(UUID bootstrapClinic, String email, String password,
                                      String resetBaseUrl) {
        return new AuthProperties("test-secret-that-is-at-least-32-chars!!", "doctor-desk",
                900, 3600, 1800, 5, 900, 20, 300, List.of(), resetBaseUrl,
                bootstrapClinic, "Boss", email, "", password);
    }

    private ClinicUser user(String email, String phone) {
        return new ClinicUser(UUID.randomUUID(), CLINIC, "User", email, phone, "$2a$hash",
                ClinicRole.ADMIN, null, true, null, 0, null, Instant.now(), Instant.now());
    }

    @Test
    void bootstrapSeedsAdminOnceAndIsIdempotent() {
        ClinicUserRepository users = mock(ClinicUserRepository.class);
        AuthService auth = mock(AuthService.class);
        AuthProperties props = properties(CLINIC, "Admin@Clinic.example", "bootstrap-pass", "");
        when(users.findByLoginIdentifier("admin@clinic.example", null))
                .thenReturn(Optional.empty());
        new AuthBootstrap(props, users, auth).run(null);
        ArgumentCaptor<NewUser> captor = ArgumentCaptor.forClass(NewUser.class);
        verify(auth).createUserInClinic(eq(CLINIC), isNull(), captor.capture());
        assertThat(captor.getValue().role()).isEqualTo(ClinicRole.ADMIN);
        assertThat(captor.getValue().email()).isEqualTo("admin@clinic.example");

        // Second boot: login exists, nothing is overwritten.
        when(users.findByLoginIdentifier("admin@clinic.example", null))
                .thenReturn(Optional.of(user("admin@clinic.example", null)));
        new AuthBootstrap(props, users, auth).run(null);
        verify(auth).createUserInClinic(eq(CLINIC), isNull(), any());
    }

    @Test
    void bootstrapUnconfiguredDoesNothing() {
        ClinicUserRepository users = mock(ClinicUserRepository.class);
        AuthService auth = mock(AuthService.class);
        new AuthBootstrap(properties(null, "", "", ""), users, auth).run(null);
        verify(auth, never()).createUserInClinic(any(), any(), any());
    }

    @Test
    void resetDeliverySendsWhatsAppLinkToPhoneUsers() {
        ClinicRepository clinics = mock(ClinicRepository.class);
        OutboundMessenger outbound = mock(OutboundMessenger.class);
        Clinic clinic = new Clinic(CLINIC, "Smile Clinic", "pn-1", "+919800000000",
                java.time.ZoneId.of("Asia/Kolkata"), 15);
        when(clinics.findActiveById(CLINIC)).thenReturn(Optional.of(clinic));
        WhatsAppPasswordResetDelivery delivery = new WhatsAppPasswordResetDelivery(
                clinics, outbound, properties(null, "", "", "https://doctor-desk-pi.vercel.app/"));
        UUID tokenId = UUID.randomUUID();
        delivery.deliver(user("admin@clinic.example", "+919876543210"), "raw-token", tokenId);

        ArgumentCaptor<OutMsg> msg = ArgumentCaptor.forClass(OutMsg.class);
        verify(outbound).sendToStaff(eq(clinic), eq("+919876543210"),
                eq("password-reset:" + tokenId), msg.capture());
        assertThat(msg.getValue().content().toString())
                .contains("https://doctor-desk-pi.vercel.app/reset-password?token=raw-token");
    }

    @Test
    void resetDeliverySkipsEmailOnlyAndInactiveClinic() {
        ClinicRepository clinics = mock(ClinicRepository.class);
        OutboundMessenger outbound = mock(OutboundMessenger.class);
        WhatsAppPasswordResetDelivery delivery = new WhatsAppPasswordResetDelivery(
                clinics, outbound, properties(null, "", "", ""));
        delivery.deliver(user("admin@clinic.example", null), "raw-token", UUID.randomUUID());
        when(clinics.findActiveById(CLINIC)).thenReturn(Optional.empty());
        delivery.deliver(user(null, "+919876543210"), "raw-token", UUID.randomUUID());
        verify(outbound, never()).sendToStaff(any(), any(), any(), any());
    }

    @Test
    void baselineDefinesAuthTablesAndConstraints() throws Exception {
        String sql = Files.readString(Path.of(
                "src/main/resources/db/migration/V1__init_schema.sql"));
        assertThat(sql)
                .contains("CREATE TABLE t_clinic_user")
                .contains("password_hash")
                .contains("role IN ('ADMIN', 'RECEPTION', 'DOCTOR')")
                .contains("doctor_id")
                .contains("last_login_at")
                .contains("CREATE TABLE t_clinic_refresh_token")
                .contains("token_hash")
                .contains("family_id")
                .contains("CREATE TABLE t_clinic_password_reset_token")
                .contains("CREATE TABLE t_clinic_auth_audit")
                .contains("LOGIN_FAILED")
                .contains("ROLE_CHANGED");
    }

    @Test
    void securityConfigEphemeralKeyWhenSecretUnset() {
        SecurityConfig config = new SecurityConfig(
                properties(null, "", "", ""));
        // properties() above sets a secret; rebuild with a blank one.
        AuthProperties blank = new AuthProperties("", "doctor-desk", 900, 3600, 1800,
                5, 900, 20, 300, List.of("https://doctor-desk-pi.vercel.app"), "",
                null, "", "", "", "");
        SecurityConfig blankConfig = new SecurityConfig(blank);
        assertThat(blankConfig.jwtSecretKey()).isNotNull();
        assertThat(config.jwtSecretKey()).isNotNull();
        assertThat(blankConfig.passwordEncoder().encode("password-123")).startsWith("$2");
        assertThat(blankConfig.corsConfigurationSource()).isNotNull();
    }
}
