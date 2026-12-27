package com.shivam.doctordesk.portal;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.AuditView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.Command;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.ImpactView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.NonResponderView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.RevocationView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.UnavailabilityView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

/**
 * Clinic-portal doctor unavailability (issue #36). Every endpoint
 * requires a clinic JWT; clinic and role come from the token — there
 * is no {@code clinic_id} in any path, query or body. ADMIN/RECEPTION
 * manage every doctor; a DOCTOR user only their own unavailability.
 * Another clinic's ids answer 404, role denial 403, state conflicts
 * 409, all RFC 9457 problem+json.
 *
 * <pre>
 * POST   /api/doctors/{id}/unavailability/preview   dry-run impact, no save
 * POST   /api/doctors/{id}/unavailability           mark unavailable (201)
 * GET    /api/doctors/{id}/unavailability?from=&amp;to=&amp;status=
 * GET    /api/doctors/{id}/unavailability/{uid}     record + current impact
 * POST   /api/doctors/{id}/unavailability/{uid}/preview  re-preview draft
 * POST   /api/doctors/{id}/unavailability/{uid}/confirm  notify patients
 * DELETE /api/doctors/{id}/unavailability/{uid}     revoke future leave
 * GET    /api/doctors/{id}/unavailability/{uid}/audit
 * GET    /api/doctors/{id}/unavailability/{uid}/non-responders?reason=&amp;limit=
 * </pre>
 *
 * <p>Body: {@code {date, fromTime?, toTime?, fullDay?, kind?, reason?,
 * confirm?}} — aliases {@code unavailableDate}, {@code start}/{@code end}
 * and {@code reasonInternal} are accepted. Omitting the times (or
 * {@code fullDay=true}) is a full day; {@code kind} defaults to
 * {@code LEAVE}/{@code BREAK}. The date may be today (effective
 * immediately) or future. Creating blocks the affected windows and
 * marks booked appointments {@code RESCHEDULE_REQUIRED} atomically;
 * patients are notified with reschedule/cancel options on confirm
 * (or immediately with {@code confirm=true}) and are never silently
 * cancelled. See {@code docs/PORTAL_UNAVAILABILITY.md}.
 */
@RestController
@RequestMapping("/api/doctors/{doctorId}/unavailability")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION', 'DOCTOR')")
public class PortalUnavailabilityController {

    private final PortalUnavailabilityService unavailability;

    public PortalUnavailabilityController(PortalUnavailabilityService unavailability) {
        this.unavailability = unavailability;
    }

    /** Mark-unavailability / preview request; see class javadoc. */
    public record UnavailabilityRequest(
            @JsonAlias("unavailableDate") LocalDate date,
            @JsonAlias("start") LocalTime fromTime,
            @JsonAlias("end") LocalTime toTime,
            Boolean fullDay,
            Kind kind,
            @JsonAlias("reasonInternal") @Size(max = 1000) String reason,
            Boolean confirm) {

        Command toCommand() {
            return new Command(date, fromTime, toTime, fullDay, kind, reason, confirm);
        }
    }

    /** Dry-run impact: affected windows + booked patients, nothing saved. */
    @PostMapping("/preview")
    public ImpactView previewImpact(@PathVariable UUID doctorId,
                                    @Valid @RequestBody UnavailabilityRequest request) {
        return unavailability.previewImpact(ClinicPrincipal.requireCurrent(), doctorId,
                request.toCommand());
    }

    /** Marks the doctor unavailable (draft + applied impact; see javadoc). */
    @PostMapping
    public ResponseEntity<UnavailabilityView> create(
            @PathVariable UUID doctorId,
            @Valid @RequestBody UnavailabilityRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(unavailability.create(
                ClinicPrincipal.requireCurrent(), doctorId, request.toCommand()));
    }

    @GetMapping
    public List<UnavailabilityView> list(
            @PathVariable UUID doctorId,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Status status) {
        return unavailability.list(ClinicPrincipal.requireCurrent(), doctorId, from, to, status);
    }

    @GetMapping("/{unavailabilityId}")
    public UnavailabilityView get(@PathVariable UUID doctorId,
                                  @PathVariable UUID unavailabilityId) {
        return unavailability.get(ClinicPrincipal.requireCurrent(), doctorId, unavailabilityId);
    }

    /** Re-preview a draft (idempotent); notified/closed records read back impact. */
    @PostMapping("/{unavailabilityId}/preview")
    public UnavailabilityView preview(@PathVariable UUID doctorId,
                                      @PathVariable UUID unavailabilityId) {
        return unavailability.preview(ClinicPrincipal.requireCurrent(), doctorId,
                unavailabilityId);
    }

    /** Queues patient reschedule/cancel notices; idempotent. */
    @PostMapping("/{unavailabilityId}/confirm")
    public UnavailabilityView confirm(@PathVariable UUID doctorId,
                                      @PathVariable UUID unavailabilityId) {
        return unavailability.confirm(ClinicPrincipal.requireCurrent(), doctorId,
                unavailabilityId);
    }

    /** Revokes a future unavailability and restores still-future windows. */
    @DeleteMapping("/{unavailabilityId}")
    public RevocationView revoke(@PathVariable UUID doctorId,
                                 @PathVariable UUID unavailabilityId) {
        return unavailability.revoke(ClinicPrincipal.requireCurrent(), doctorId,
                unavailabilityId);
    }

    /** Who/when/reason/notified audit trail for one record. */
    @GetMapping("/{unavailabilityId}/audit")
    public AuditView audit(@PathVariable UUID doctorId,
                           @PathVariable UUID unavailabilityId) {
        return unavailability.audit(ClinicPrincipal.requireCurrent(), doctorId, unavailabilityId);
    }

    /** Reception manual-contact list: failed deliveries + non-responders. */
    @GetMapping("/{unavailabilityId}/non-responders")
    public List<NonResponderView> nonResponders(
            @PathVariable UUID doctorId,
            @PathVariable UUID unavailabilityId,
            @RequestParam(required = false) FollowUpReason reason,
            @RequestParam(required = false) Integer limit) {
        return unavailability.nonResponders(ClinicPrincipal.requireCurrent(), doctorId,
                unavailabilityId, reason, limit);
    }
}
