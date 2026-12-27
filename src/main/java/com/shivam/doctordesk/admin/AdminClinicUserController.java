package com.shivam.doctordesk.admin;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.AuthController.UserResponse;
import com.shivam.doctordesk.auth.AuthService;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicUserController.CreateUserRequest;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;

import jakarta.validation.Valid;

/**
 * Pilot seed path for clinic users (issue #33): creates/lists the users
 * of one clinic under the existing admin API, so the first ADMIN can be
 * created with the shared {@code X-Admin-Api-Key} before anyone can log
 * in. A clinic ADMIN JWT for the same clinic is also accepted (the
 * interceptor enforces clinic + role); RECEPTION/DOCTOR JWTs are
 * rejected here because user management is ADMIN-only. Day-to-day user
 * management belongs on {@code /api/clinic/users}, where the clinic
 * comes from the token.
 *
 * <pre>
 * POST /api/admin/clinics/{clinicId}/users   create user (201)
 * GET  /api/admin/clinics/{clinicId}/users   list users
 * </pre>
 */
@RestController
@RequestMapping("/api/admin/clinics/{clinicId}/users")
// Authorization is enforced by AdminApiKeyInterceptor (pilot admin key or
// clinic ADMIN JWT, tenant-checked) before this controller runs; there is
// deliberately no method-security rule that would block the admin-key
// bootstrap path, and the service/controller re-check ADMIN for JWTs.
@PreAuthorize("permitAll()")
public class AdminClinicUserController {

    private final AuthService auth;
    private final ClinicRepository clinics;

    public AdminClinicUserController(AuthService auth, ClinicRepository clinics) {
        this.auth = auth;
        this.clinics = clinics;
    }

    @PostMapping
    public ResponseEntity<UserResponse> create(@PathVariable UUID clinicId,
                                               @Valid @RequestBody CreateUserRequest request) {
        requireActiveClinic(clinicId);
        UUID actorUserId = ClinicPrincipal.current()
                .map(ClinicPrincipal::userId)
                .orElse(null);
        return ResponseEntity.status(HttpStatus.CREATED).body(UserResponse.from(
                auth.createUserInClinic(clinicId, actorUserId, request.toNewUser())));
    }

    @GetMapping
    public List<UserResponse> list(@PathVariable UUID clinicId) {
        requireActiveClinic(clinicId);
        // A JWT caller must be an ADMIN of this clinic (interceptor has
        // already checked clinic scope; role is re-checked here). The
        // admin-key pilot path has no principal and is allowed.
        ClinicPrincipal.current().ifPresent(principal ->
                principal.requireRole(com.shivam.doctordesk.auth.ClinicRole.ADMIN));
        return auth.listUsersForAdmin(clinicId).stream()
                .map(UserResponse::from)
                .toList();
    }

    private void requireActiveClinic(UUID clinicId) {
        clinics.findActiveById(clinicId)
                .orElseThrow(() -> new ClinicNotFoundException(
                        "clinic " + clinicId + " not found or not active"));
    }
}
