package com.shivam.doctordesk.auth;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.shivam.doctordesk.auth.AuthService.NewUser;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Edge branches of clinic auth (issue #33): validation, guards, fallbacks. */
class AuthEdgeCaseTests {

    private static final String SECRET = "test-secret-that-is-at-least-32-chars!!";

    private AuthProperties props(String secret, long accessTtl, int maxFailed, int rate,
                                 UUID bootstrapClinic, String email, String phone,
                                 String password, String name) {
        return new AuthProperties(secret, "doctor-desk", accessTtl, 3600, 1800,
                maxFailed, 900, rate, 300, List.of(), "",
                bootstrapClinic, name, email, phone, password);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void propertiesRejectInvalidValuesAndBootstrapVariants() {
        assertThatThrownBy(() -> props(SECRET, 900, 0, 20, null, "", "", "", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> props(SECRET, 900, 5, 0, null, "", "", "", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(props("", 900, 5, 20, null, "", "", "", "").jwtSecret()).isEmpty();
        UUID clinic = UUID.randomUUID();
        assertThat(props(SECRET, 900, 5, 20, clinic, "", "+919876543210", "password-123", "")
                .bootstrapConfigured()).isTrue();
        assertThat(props(SECRET, 900, 5, 20, clinic, "a@b.example", "", "", "")
                .bootstrapConfigured()).isFalse();
        assertThat(props(SECRET, 900, 5, 20, null, "a@b.example", "", "password-123", "")
                .bootstrapConfigured()).isFalse();
    }

    @Test
    void principalCurrentAndActorFallbacks() {
        assertThat(ClinicPrincipal.current()).isEmpty();
        assertThatThrownBy(ClinicPrincipal::requireCurrent)
                .isInstanceOf(AuthException.class);
        // Non-clinic authentication is not a clinic principal.
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("someone", null, List.of()));
        assertThat(ClinicPrincipal.current()).isEmpty();

        ClinicPrincipal noName = new ClinicPrincipal(UUID.randomUUID(), UUID.randomUUID(),
                ClinicRole.ADMIN, null, " ", null);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(noName, null, List.of()));
        assertThat(ClinicPrincipal.actorOr("header")).isEqualTo(noName.userId().toString());
        assertThat(noName.hasRole(ClinicRole.ADMIN, ClinicRole.RECEPTION)).isTrue();
        assertThat(noName.hasRole(ClinicRole.DOCTOR)).isFalse();
        assertThatThrownBy(() -> noName.assertSameClinic(null))
                .isInstanceOf(AuthException.class);
        ClinicPrincipal doctorNoLink = new ClinicPrincipal(UUID.randomUUID(), UUID.randomUUID(),
                ClinicRole.DOCTOR, null, "Dr", null);
        assertThatThrownBy(() -> doctorNoLink.assertCanManageDoctor(UUID.randomUUID()))
                .isInstanceOf(AuthException.class);
    }

    @Test
    void rateLimiterHandlesBlankKeys() {
        AuthProperties p = props(SECRET, 900, 5, 1, null, "", "", "", "");
        LoginRateLimiter limiter = new LoginRateLimiter(p, Clock.systemUTC());
        limiter.checkAndRecord(null);
        assertThatThrownBy(() -> limiter.checkAndRecord("  "))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status().value()).isEqualTo(429);
    }

    @Test
    void bootstrapDefaultsNameAndDeliveryWithoutBaseUrlSendsCode() {
        UUID clinicId = UUID.randomUUID();
        ClinicUserRepository users = mock(ClinicUserRepository.class);
        AuthService auth = mock(AuthService.class);
        when(users.findByLoginIdentifier(null, "+919876543210")).thenReturn(Optional.empty());
        AuthProperties p = new AuthProperties(SECRET, "doctor-desk", 900, 3600, 1800,
                5, 900, 20, 300, List.of(), "", clinicId, "", "", "9876543210",
                "bootstrap-pass");
        new AuthBootstrap(p, users, auth).run(null);
        verify(auth).createUserInClinic(eq(clinicId), isNull(),
                org.mockito.ArgumentMatchers.argThat((NewUser u) ->
                        u.name().equals("Clinic Admin") && u.phone().equals("+919876543210")));

        ClinicRepository clinics = mock(ClinicRepository.class);
        OutboundMessenger outbound = mock(OutboundMessenger.class);
        when(clinics.findActiveById(clinicId)).thenReturn(Optional.of(new Clinic(
                clinicId, "Clinic", "pn", "+919800000000",
                java.time.ZoneId.of("Asia/Kolkata"), 15)));
        WhatsAppPasswordResetDelivery delivery = new WhatsAppPasswordResetDelivery(
                clinics, outbound, p);
        var user = new ClinicUserRepository.ClinicUser(UUID.randomUUID(), clinicId, "User",
                null, "+919876543210", "$2a$hash", ClinicRole.ADMIN, null, true,
                null, 0, null, java.time.Instant.now(), java.time.Instant.now());
        delivery.deliver(user, "raw-code", UUID.randomUUID());
        verify(outbound).sendToStaff(any(), eq("+919876543210"), any(),
                org.mockito.ArgumentMatchers.argThat(msg ->
                        msg.content().toString().contains("reset code: raw-code")));
    }

    @Test
    void normalizeHelpers() {
        assertThat(AuthService.normalizeEmail("  A@B.Example ")).isEqualTo("a@b.example");
        assertThat(AuthService.normalizeEmail(null)).isNull();
        assertThat(AuthService.normalizeEmail(" ")).isNull();
        assertThat(AuthService.normalizePhone("9876543210")).isEqualTo("+919876543210");
        assertThat(AuthService.normalizePhone("+91 98765 43210")).isEqualTo("+919876543210");
        assertThat(AuthService.normalizePhone(null)).isNull();
        assertThatThrownBy(() -> AuthService.normalizePhone("123"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuthService.requirePasswordStrength(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuthService.requirePasswordStrength("x".repeat(101)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
