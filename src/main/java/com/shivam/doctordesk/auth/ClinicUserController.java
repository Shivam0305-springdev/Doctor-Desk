package com.shivam.doctordesk.auth;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.AuthController.UserResponse;
import com.shivam.doctordesk.auth.AuthService.NewUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Clinic user management for the portal (issue #33). ADMIN-only, and
 * always scoped to the clinic in the caller's JWT — there is no
 * clinic_id in any path or body here, and another clinic's user id
 * answers 404. Role changes/deactivation are audited and revoke the
 * target's refresh tokens.
 *
 * <pre>
 * POST  /api/clinic/users                 create (201)
 * GET   /api/clinic/users                 list own clinic
 * GET   /api/clinic/users/{userId}        one user
 * PATCH /api/clinic/users/{userId}/role   {role, doctorId?}
 * POST  /api/clinic/users/{userId}/deactivate
 * </pre>
 */
@RestController
@RequestMapping("/api/clinic/users")
@PreAuthorize("hasRole('ADMIN')")
public class ClinicUserController {

    private final AuthService auth;

    public ClinicUserController(AuthService auth) {
        this.auth = auth;
    }

    /** No clinicId field by design: the tenant comes from the token. */
    public record CreateUserRequest(
            @NotBlank @Size(max = 150) String name,
            @Size(max = 254) String email,
            @Size(max = 20) String phone,
            @NotBlank @Size(min = 8, max = 100) String password,
            ClinicRole role,
            UUID doctorId) {

        public NewUser toNewUser() {
            return new NewUser(name, email, phone, password, role, doctorId);
        }
    }

    public record ChangeRoleRequest(@NotNull ClinicRole role, UUID doctorId) {
    }

    @PostMapping
    public ResponseEntity<UserResponse> create(
            @Valid @RequestBody CreateUserRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(UserResponse.from(
                auth.createUser(ClinicPrincipal.requireCurrent(), request.toNewUser())));
    }

    @GetMapping
    public List<UserResponse> list() {
        return auth.listUsers(ClinicPrincipal.requireCurrent()).stream()
                .map(UserResponse::from)
                .toList();
    }

    @GetMapping("/{userId}")
    public UserResponse get(@PathVariable UUID userId) {
        return UserResponse.from(auth.getUser(ClinicPrincipal.requireCurrent(), userId));
    }

    @PatchMapping("/{userId}/role")
    public UserResponse changeRole(@PathVariable UUID userId,
                                   @Valid @RequestBody ChangeRoleRequest request) {
        return UserResponse.from(auth.changeRole(
                ClinicPrincipal.requireCurrent(), userId, request.role(), request.doctorId()));
    }

    @PostMapping("/{userId}/deactivate")
    public UserResponse deactivate(@PathVariable UUID userId) {
        return UserResponse.from(
                auth.deactivateUser(ClinicPrincipal.requireCurrent(), userId));
    }
}
