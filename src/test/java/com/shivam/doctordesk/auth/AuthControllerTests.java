package com.shivam.doctordesk.auth;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.shivam.doctordesk.auth.AuthService.TokenPair;
import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Auth + clinic-user HTTP layer (issue #33): token response shape for
 * the frontend, problem+json errors, ADMIN-only user management with
 * the clinic taken from the principal, cross-clinic 404 and role 403.
 */
class AuthControllerTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID ADMIN_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();

    private AuthService auth;
    private MockMvc mvc;

    private ClinicUser user(ClinicRole role) {
        return new ClinicUser(USER_ID, CLINIC, "User", "user@clinic.example", null,
                "$2a$hash", role, null, true, null, 0, null,
                Instant.now(), Instant.now());
    }

    private void authenticate(ClinicRole role) {
        ClinicPrincipal principal = new ClinicPrincipal(ADMIN_ID, CLINIC, role, null,
                "Admin", "admin@clinic.example");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority(role.authority()))));
    }

    @BeforeEach
    void setUp() {
        auth = mock(AuthService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new AuthController(auth), new ClinicUserController(auth))
                .setControllerAdvice(new AuthApiExceptionHandler())
                .setValidator(validator)
                .build();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void loginReturnsTokenPairAndUserForFrontend() throws Exception {
        when(auth.login(eq("admin@clinic.example"), eq("correct-password"), any()))
                .thenReturn(new TokenPair("access-jwt", "refresh-opaque", 900,
                        user(ClinicRole.ADMIN)));
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"identifier":"admin@clinic.example","password":"correct-password"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("access-jwt"))
                .andExpect(jsonPath("$.refreshToken").value("refresh-opaque"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.user.clinicId").value(CLINIC.toString()))
                .andExpect(jsonPath("$.user.role").value("ADMIN"));
    }

    @Test
    void loginFailureIsProblemJson401AndValidationIs400() throws Exception {
        when(auth.login(any(), any(), any()))
                .thenThrow(AuthException.unauthorized("Invalid email/phone or password."));
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"identifier":"a@b.example","password":"wrong-password"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("not-json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void refreshLogoutMeAndPasswordResetEndpoints() throws Exception {
        when(auth.refresh(eq("old-refresh"), any()))
                .thenReturn(new TokenPair("new-access", "new-refresh", 900,
                        user(ClinicRole.RECEPTION)));
        mvc.perform(post("/api/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"old-refresh"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refreshToken").value("new-refresh"));

        mvc.perform(post("/api/auth/logout").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"new-refresh"}
                                """))
                .andExpect(status().isNoContent());
        verify(auth).logout(eq("new-refresh"), any());

        authenticate(ClinicRole.RECEPTION);
        mvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clinicId").value(CLINIC.toString()))
                .andExpect(jsonPath("$.role").value("RECEPTION"));

        mvc.perform(post("/api/auth/password-reset/request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"identifier":"user@clinic.example"}
                                """))
                .andExpect(status().isAccepted());
        mvc.perform(post("/api/auth/password-reset/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"raw-token","newPassword":"brand-new-password"}
                                """))
                .andExpect(status().isNoContent());
    }

    @Test
    void meWithoutLoginIs401() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void adminManagesUsersInOwnClinic() throws Exception {
        authenticate(ClinicRole.ADMIN);
        when(auth.createUser(any(), any())).thenReturn(user(ClinicRole.RECEPTION));
        when(auth.listUsers(any())).thenReturn(List.of(user(ClinicRole.RECEPTION)));
        when(auth.getUser(any(), eq(USER_ID))).thenReturn(user(ClinicRole.RECEPTION));
        when(auth.changeRole(any(), eq(USER_ID), eq(ClinicRole.DOCTOR), any()))
                .thenReturn(user(ClinicRole.DOCTOR));
        when(auth.deactivateUser(any(), eq(USER_ID))).thenReturn(user(ClinicRole.RECEPTION));

        mvc.perform(post("/api/clinic/users").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"User","email":"user@clinic.example",
                                 "password":"password-123","role":"RECEPTION"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.clinicId").value(CLINIC.toString()));
        mvc.perform(get("/api/clinic/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].email").value("user@clinic.example"));
        mvc.perform(get("/api/clinic/users/" + USER_ID)).andExpect(status().isOk());
        mvc.perform(patch("/api/clinic/users/" + USER_ID + "/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"role":"DOCTOR","doctorId":"%s"}
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("DOCTOR"));
        mvc.perform(post("/api/clinic/users/" + USER_ID + "/deactivate"))
                .andExpect(status().isOk());
    }

    @Test
    void roleDenialIs403AndCrossClinicUserIs404() throws Exception {
        authenticate(ClinicRole.RECEPTION);
        when(auth.createUser(any(), any()))
                .thenThrow(AuthException.forbidden("Role RECEPTION cannot perform this action."));
        mvc.perform(post("/api/clinic/users").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"User","email":"user@clinic.example",
                                 "password":"password-123","role":"RECEPTION"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        authenticate(ClinicRole.ADMIN);
        when(auth.getUser(any(), eq(USER_ID)))
                .thenThrow(AuthException.notFound("User not found in this clinic."));
        mvc.perform(get("/api/clinic/users/" + USER_ID))
                .andExpect(status().isNotFound());
    }
}
