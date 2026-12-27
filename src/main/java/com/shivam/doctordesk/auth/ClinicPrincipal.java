package com.shivam.doctordesk.auth;

import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The authenticated clinic user, built from the JWT access-token claims
 * (issue #33). This is the single source of tenant identity for portal
 * and admin APIs: {@code clinicId} always comes from the token, never
 * from a request body or path supplied by a portal client.
 *
 * <p>Later portal endpoints should take the principal (via
 * {@link #current()} or {@code @AuthenticationPrincipal}) and guard with
 * {@link #requireRole(ClinicRole...)} /
 * {@link #assertCanManageDoctor(UUID)} plus {@code @PreAuthorize}
 * annotations; the service layer re-checks the same rules.
 */
public record ClinicPrincipal(UUID userId, UUID clinicId, ClinicRole role,
                              UUID doctorId, String name, String email) {

    /** The principal of the current request, when a clinic JWT authenticated it. */
    public static Optional<ClinicPrincipal> current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof ClinicPrincipal principal) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }

    /** The current principal, or 401 when the request has no clinic login. */
    public static ClinicPrincipal requireCurrent() {
        return current().orElseThrow(
                () -> AuthException.unauthorized("A clinic login is required."));
    }

    /**
     * Audit actor for staff actions: the logged-in user when a JWT
     * authenticated the request (the {@code X-Admin-Actor} header is then
     * ignored, so staff cannot spoof each other), otherwise the header
     * value from the pilot admin-key path.
     */
    public static String actorOr(String headerActor) {
        return current()
                .map(principal -> principal.name() == null || principal.name().isBlank()
                        ? principal.userId().toString()
                        : principal.name())
                .orElse(headerActor);
    }

    public boolean hasRole(ClinicRole... roles) {
        return Arrays.asList(roles).contains(role);
    }

    /** 403 unless this user has one of the given roles. */
    public void requireRole(ClinicRole... roles) {
        if (!hasRole(roles)) {
            throw AuthException.forbidden(
                    "Role " + role + " cannot perform this action.");
        }
    }

    /**
     * Tenant guard: 404 (not 403, so other clinics' ids are not
     * confirmable) when {@code otherClinicId} is not this user's clinic.
     */
    public void assertSameClinic(UUID otherClinicId) {
        if (otherClinicId == null || !clinicId.equals(otherClinicId)) {
            throw AuthException.notFound("Resource not found in this clinic.");
        }
    }

    /**
     * Doctor-schedule guard for portal APIs: ADMIN/RECEPTION may manage
     * any doctor of their clinic; a DOCTOR may only manage their own
     * schedule.
     */
    public void assertCanManageDoctor(UUID targetDoctorId) {
        if (role == ClinicRole.DOCTOR
                && (doctorId == null || !doctorId.equals(targetDoctorId))) {
            throw AuthException.forbidden(
                    "Doctors can only manage their own schedule.");
        }
    }
}
