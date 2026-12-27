package com.shivam.doctordesk.auth;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The real Spring Security filter chain (issue #33) in a booted
 * context: /api/** authenticated, webhook/health/auth-login public,
 * invalid Bearer rejected, method-security role denial, and CORS
 * limited to the configured frontend origins.
 */
@SpringBootTest(properties = {
        "auth.jwt-secret=test-secret-that-is-at-least-32-chars!!",
        "admin.api-key=test-admin-key",
        "whatsapp.api.access-token=test-token",
        "wa.verify-token=test-verify",
        "wa.app-secret=test-secret",
        "slot-generation.enabled=false",
        "notifications.dispatch.enabled=false",
        "notifications.reminder.enabled=false",
        "notifications.handoff.enabled=false"
})
@AutoConfigureMockMvc
class SecurityFilterChainTests {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JwtEncoder jwtEncoder;

    private String token(ClinicRole role) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("doctor-desk")
                .subject(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .claim("clinic_id", UUID.randomUUID().toString())
                .claim("role", role.name())
                .claim("name", "Staff")
                .build();
        return jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    @Test
    void apiRequiresAuthenticationButWebhookAndHealthArePublic() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/clinic/users")).andExpect(status().isUnauthorized());
        // Public paths reach their handlers (webhook handshake 400s on
        // missing hub params, health has no actuator here -> 404);
        // crucially neither is a 401 from the security chain.
        mvc.perform(get("/webhook")).andExpect(status().isBadRequest());
        mvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
        // Login is public (reaches the service; DB has no auth tables in
        // this slice, so only assert it is not blocked by security).
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void validJwtAuthenticatesAndInvalidJwtIs401() throws Exception {
        mvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + token(ClinicRole.RECEPTION)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RECEPTION"));
        mvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized());
        // Even on the admin path, a presented-but-invalid token is 401,
        // never a silent fall-through to the admin key.
        mvc.perform(get("/api/admin/clinics/" + UUID.randomUUID() + "/users")
                        .header("Authorization", "Bearer not-a-jwt")
                        .header("X-Admin-Api-Key", "test-admin-key"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void methodSecurityDeniesReceptionUserManagement() throws Exception {
        mvc.perform(post("/api/clinic/users")
                        .header("Authorization", "Bearer " + token(ClinicRole.RECEPTION))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"User","email":"user@clinic.example",
                                 "password":"password-123","role":"RECEPTION"}
                                """))
                .andExpect(status().isForbidden());
    }

    @Test
    void corsOnlyForConfiguredFrontendOrigins() throws Exception {
        mvc.perform(options("/api/auth/login")
                        .header("Origin", "https://doctor-desk-pi.vercel.app")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin",
                        "https://doctor-desk-pi.vercel.app"));
        mvc.perform(options("/api/auth/login")
                        .header("Origin", "https://evil.example")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type"))
                .andExpect(status().isForbidden());
    }
}
