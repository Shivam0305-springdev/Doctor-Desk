package com.shivam.doctordesk.auth;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.AuthService.TokenPair;
import com.shivam.doctordesk.auth.ClinicUserRepository.ClinicUser;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Clinic-portal auth API (issue #33). How the frontend logs in:
 *
 * <pre>
 * POST /api/auth/login    {identifier, password}
 *   -&gt; {accessToken, refreshToken, tokenType:"Bearer", expiresIn, user}
 *   Send the access token as "Authorization: Bearer &lt;accessToken&gt;".
 *   It is short-lived (15 min default); the clinic/role come from its
 *   claims, so the frontend never sends a clinic_id.
 * POST /api/auth/refresh  {refreshToken} -&gt; a NEW token pair (rotation:
 *   discard the old refresh token; reusing it revokes the session).
 * POST /api/auth/logout   {refreshToken} -&gt; 204, refresh token revoked.
 * GET  /api/auth/me       -&gt; the logged-in user (Bearer required).
 * POST /api/auth/password-reset/request {identifier} -&gt; always 202.
 * POST /api/auth/password-reset/confirm {token, newPassword} -&gt; 204.
 * </pre>
 *
 * Store the refresh token somewhere safe (it is the long-lived
 * credential); never log either token.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    public record LoginRequest(@NotBlank @Size(max = 254) String identifier,
                               @NotBlank @Size(max = 100) String password) {
    }

    public record RefreshRequest(@NotBlank @Size(max = 512) String refreshToken) {
    }

    public record PasswordResetRequest(@NotBlank @Size(max = 254) String identifier) {
    }

    public record PasswordResetConfirm(@NotBlank @Size(max = 512) String token,
                                       @NotBlank @Size(min = 8, max = 100) String newPassword) {
    }

    public record UserResponse(UUID id, UUID clinicId, String name, String email, String phone,
                               ClinicRole role, UUID doctorId, boolean active) {

        public static UserResponse from(ClinicUser user) {
            return new UserResponse(user.id(), user.clinicId(), user.name(), user.email(),
                    user.phone(), user.role(), user.doctorId(), user.active());
        }

        public static UserResponse from(ClinicPrincipal principal) {
            return new UserResponse(principal.userId(), principal.clinicId(), principal.name(),
                    principal.email(), null, principal.role(), principal.doctorId(), true);
        }
    }

    public record TokenResponse(String accessToken, String refreshToken, String tokenType,
                                long expiresIn, UserResponse user) {

        static TokenResponse from(TokenPair pair) {
            return new TokenResponse(pair.accessToken(), pair.refreshToken(), "Bearer",
                    pair.accessTokenExpiresInSeconds(), UserResponse.from(pair.user()));
        }
    }

    @PreAuthorize("permitAll()")
    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest request,
                               HttpServletRequest httpRequest) {
        return TokenResponse.from(auth.login(
                request.identifier(), request.password(), httpRequest.getRemoteAddr()));
    }

    @PreAuthorize("permitAll()")
    @PostMapping("/refresh")
    public TokenResponse refresh(@Valid @RequestBody RefreshRequest request,
                                 HttpServletRequest httpRequest) {
        return TokenResponse.from(auth.refresh(
                request.refreshToken(), httpRequest.getRemoteAddr()));
    }

    @PreAuthorize("permitAll()")
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest request,
                                       HttpServletRequest httpRequest) {
        auth.logout(request.refreshToken(), httpRequest.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/me")
    public UserResponse me() {
        return UserResponse.from(ClinicPrincipal.requireCurrent());
    }

    /** Always 202, whether or not the identifier belongs to a user. */
    @PreAuthorize("permitAll()")
    @PostMapping("/password-reset/request")
    public ResponseEntity<Void> requestPasswordReset(
            @Valid @RequestBody PasswordResetRequest request, HttpServletRequest httpRequest) {
        auth.requestPasswordReset(request.identifier(), httpRequest.getRemoteAddr());
        return ResponseEntity.accepted().build();
    }

    @PreAuthorize("permitAll()")
    @PostMapping("/password-reset/confirm")
    public ResponseEntity<Void> confirmPasswordReset(
            @Valid @RequestBody PasswordResetConfirm request, HttpServletRequest httpRequest) {
        auth.resetPassword(request.token(), request.newPassword(), httpRequest.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }
}
