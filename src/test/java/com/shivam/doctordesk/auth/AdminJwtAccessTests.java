package com.shivam.doctordesk.auth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.shivam.doctordesk.admin.AdminApiExceptionHandler;
import com.shivam.doctordesk.admin.AdminApiKeyInterceptor;
import com.shivam.doctordesk.admin.AdminClinicUserController;
import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin API with clinic JWTs (issue #33): tenant isolation (cross-clinic
 * path clinic = 404), DOCTOR read-only, user management ADMIN-only, and
 * the pilot admin key still working as the bootstrap channel.
 */
class AdminJwtAccessTests {

    private static final UUID CLINIC_A = UUID.randomUUID();
    private static final UUID CLINIC_B = UUID.randomUUID();
    private static final String API_KEY = "test-admin-key";

    private final JsonSupport json = new JsonSupport(new ObjectMapper());
    private final AdminApiKeyInterceptor interceptor = new AdminApiKeyInterceptor(json, API_KEY);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate(UUID clinicId, ClinicRole role) {
        ClinicPrincipal principal = new ClinicPrincipal(UUID.randomUUID(), clinicId, role,
                role == ClinicRole.DOCTOR ? UUID.randomUUID() : null, "Staff", null);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority(role.authority()))));
    }

    private MockHttpServletResponse preHandle(String method, String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptor.preHandle(request, response, new Object());
        response.setHeader("X-Allowed", Boolean.toString(allowed));
        return response;
    }

    @Test
    void receptionJwtWorksForOwnClinicOnly() throws Exception {
        authenticate(CLINIC_A, ClinicRole.RECEPTION);
        assertThat(preHandle("POST", "/api/admin/clinics/" + CLINIC_A + "/doctor-schedules")
                .getHeader("X-Allowed")).isEqualTo("true");
        MockHttpServletResponse crossClinic =
                preHandle("GET", "/api/admin/clinics/" + CLINIC_B + "/doctor-schedules");
        assertThat(crossClinic.getHeader("X-Allowed")).isEqualTo("false");
        assertThat(crossClinic.getStatus()).isEqualTo(404);
    }

    @Test
    void doctorJwtIsReadOnlyAndCannotManageUsers() throws Exception {
        authenticate(CLINIC_A, ClinicRole.DOCTOR);
        assertThat(preHandle("GET", "/api/admin/clinics/" + CLINIC_A + "/doctor-schedules")
                .getHeader("X-Allowed")).isEqualTo("true");
        MockHttpServletResponse mutation =
                preHandle("POST", "/api/admin/clinics/" + CLINIC_A + "/doctor-schedules");
        assertThat(mutation.getHeader("X-Allowed")).isEqualTo("false");
        assertThat(mutation.getStatus()).isEqualTo(403);
    }

    @Test
    void onlyAdminJwtCanReachUserManagement() throws Exception {
        authenticate(CLINIC_A, ClinicRole.RECEPTION);
        MockHttpServletResponse denied =
                preHandle("POST", "/api/admin/clinics/" + CLINIC_A + "/users");
        assertThat(denied.getStatus()).isEqualTo(403);

        authenticate(CLINIC_A, ClinicRole.ADMIN);
        assertThat(preHandle("POST", "/api/admin/clinics/" + CLINIC_A + "/users")
                .getHeader("X-Allowed")).isEqualTo("true");
        // Even ADMIN cannot cross clinics.
        assertThat(preHandle("POST", "/api/admin/clinics/" + CLINIC_B + "/users")
                .getStatus()).isEqualTo(404);
    }

    @Test
    void adminKeySeedPathStillCreatesAndListsUsers() throws Exception {
        AuthService auth = mock(AuthService.class);
        ClinicRepository clinics = mock(ClinicRepository.class);
        when(clinics.findActiveById(CLINIC_A)).thenReturn(Optional.of(new Clinic(
                CLINIC_A, "Clinic", "pn-1", "+919800000000",
                java.time.ZoneId.of("Asia/Kolkata"), 15)));
        ClinicUser created = new ClinicUser(UUID.randomUUID(), CLINIC_A, "Admin",
                "admin@clinic.example", null, "$2a$hash", ClinicRole.ADMIN, null, true,
                null, 0, null, Instant.now(), Instant.now());
        when(auth.createUserInClinic(eq(CLINIC_A), any(), any())).thenReturn(created);
        when(auth.listUsersForAdmin(CLINIC_A)).thenReturn(List.of(created));
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new AdminClinicUserController(auth, clinics))
                .setControllerAdvice(new AdminApiExceptionHandler())
                .setValidator(validator)
                .addInterceptors(interceptor)
                .build();

        String body = """
                {"name":"Admin","email":"admin@clinic.example",
                 "password":"correct-password","role":"ADMIN"}
                """;
        // No credential at all: 401.
        mvc.perform(post("/api/admin/clinics/" + CLINIC_A + "/users")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        // Pilot admin key: bootstrap works.
        mvc.perform(post("/api/admin/clinics/" + CLINIC_A + "/users")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("ADMIN"));
        mvc.perform(get("/api/admin/clinics/" + CLINIC_A + "/users")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].email").value("admin@clinic.example"));
        // Unknown clinic with the key: 404.
        when(clinics.findActiveById(CLINIC_B)).thenReturn(Optional.empty());
        mvc.perform(get("/api/admin/clinics/" + CLINIC_B + "/users")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void actorComesFromTokenNotHeader() {
        authenticate(CLINIC_A, ClinicRole.RECEPTION);
        assertThat(ClinicPrincipal.actorOr("spoofed-name")).isEqualTo("Staff");
        SecurityContextHolder.clearContext();
        assertThat(ClinicPrincipal.actorOr("header-actor")).isEqualTo("header-actor");
    }
}
