package com.shivam.doctordesk.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.booking.UnavailabilityService;
import com.shivam.doctordesk.booking.UnavailabilityService.Confirmation;
import com.shivam.doctordesk.booking.UnavailabilityService.Preview;
import com.shivam.doctordesk.booking.UnavailabilityNotFoundException;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Entry;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.AuditEvent;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.AuditSummary;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Admin API for the doctor-unavailability workflow (issue #14, parent #13):
 * clinic staff create a draft unavailability, preview exactly how many
 * patients it affects, and then explicitly confirm it.
 *
 * <pre>
 * POST /api/admin/clinics/{clinicId}/doctor-unavailability            create draft + preview (201)
 * POST /api/admin/clinics/{clinicId}/doctor-unavailability/{id}/preview  re-preview a draft (200)
 * POST /api/admin/clinics/{clinicId}/doctor-unavailability/{id}/confirm  explicit confirmation (200)
 * GET  /api/admin/clinics/{clinicId}/doctor-unavailability/{id}/notifications  queued notices (200)
 * </pre>
 *
 * <p>Every endpoint requires the admin API key (see
 * {@link AdminApiKeyInterceptor}). Creating or previewing sends no patient
 * message; the preview response carries the affected-patient count staff
 * confirm against. Confirmation enqueues one outbox notice per affected
 * patient (issue #16) and marks the record {@code NOTIFIED}; the
 * rate-limited dispatcher sends them afterwards. Confirmation is idempotent
 * — repeating it returns {@code alreadyConfirmed: true} and enqueues
 * nothing twice. The notifications endpoint makes delivery outcomes,
 * including {@code FAILED} notices needing manual follow-up, queryable
 * (filter with {@code ?status=FAILED}); each row's {@code kind} separates
 * the initial notice from its one reminder (issue #18), and the
 * clinic-wide receptionist list lives on
 * {@link AdminNotificationFollowUpController}.
 *
 * <p>Clinic and doctor access is validated on every call: the clinic must
 * exist and be active, the doctor must be an active doctor of that clinic,
 * and an unavailability id from another clinic is reported as not found.
 * Errors are RFC 9457 {@code application/problem+json} (see
 * {@link AdminApiExceptionHandler}).
 */
@RestController
@RequestMapping("/api/admin/clinics/{clinicId}/doctor-unavailability")
public class AdminUnavailabilityController {

    /** Optional staff identifier recorded as {@code created_by} for audit. */
    public static final String ACTOR_HEADER = "X-Admin-Actor";
    private static final String DEFAULT_ACTOR = "admin-api";
    private static final int MAX_ACTOR_LENGTH = 100;

    private final UnavailabilityService unavailability;
    private final ClinicRepository clinics;
    private final DoctorUnavailabilityRepository unavailabilityRecords;
    private final NotificationOutboxRepository outbox;
    private final UnavailabilityAuditRepository audit;

    public AdminUnavailabilityController(UnavailabilityService unavailability, ClinicRepository clinics,
                                         DoctorUnavailabilityRepository unavailabilityRecords,
                                         NotificationOutboxRepository outbox,
                                         UnavailabilityAuditRepository audit) {
        this.unavailability = unavailability;
        this.clinics = clinics;
        this.unavailabilityRecords = unavailabilityRecords;
        this.outbox = outbox;
        this.audit = audit;
    }

    /**
     * Create-draft request. A null {@code fromTime}/{@code toTime} pair means
     * the full day; a partial range needs both, with {@code fromTime} before
     * {@code toTime} (clinic-local times on {@code unavailableDate}).
     * {@code reasonInternal} is staff-only and is never sent to patients.
     */
    public record CreateUnavailabilityRequest(
            @NotNull UUID doctorId,
            @NotNull LocalDate unavailableDate,
            LocalTime fromTime,
            LocalTime toTime,
            @NotNull Kind kind,
            @Size(max = 1000) String reasonInternal) {

        @AssertTrue(message = "fromTime and toTime must both be null (full day) or both be set with fromTime before toTime")
        public boolean isTimeRangeValid() {
            if (fromTime == null || toTime == null) {
                return fromTime == null && toTime == null;
            }
            return fromTime.isBefore(toTime);
        }
    }

    /** Preview result: the draft plus the impact staff are about to confirm. */
    public record UnavailabilityPreviewResponse(
            UUID id, UUID clinicId, UUID doctorId, LocalDate unavailableDate,
            LocalTime fromTime, LocalTime toTime, boolean fullDay, Kind kind, Status status,
            String reasonInternal, String createdBy, Instant createdAt, Instant updatedAt,
            int affectedWindowCount, List<UUID> affectedWindowIds,
            int affectedPatientCount, List<UUID> affectedAppointmentIds,
            int newlyBlockedWindowCount, int newlyMarkedAppointmentCount) {

        static UnavailabilityPreviewResponse from(Preview preview) {
            DoctorUnavailability record = preview.unavailability();
            return new UnavailabilityPreviewResponse(
                    record.id(), record.clinicId(), record.doctorId(), record.unavailableDate(),
                    record.fromTime(), record.toTime(), record.isFullDay(), record.kind(), record.status(),
                    record.reasonInternal(), record.createdBy(), record.createdAt(), record.updatedAt(),
                    preview.affectedWindowCount(), preview.affectedWindowIds(),
                    preview.affectedAppointmentCount(), preview.affectedAppointmentIds(),
                    preview.newlyBlockedWindowCount(), preview.newlyMarkedAppointmentCount());
        }
    }

    /** Confirmation result; {@code alreadyConfirmed} marks an idempotent repeat. */
    public record UnavailabilityConfirmationResponse(
            UUID id, UUID clinicId, UUID doctorId, LocalDate unavailableDate,
            LocalTime fromTime, LocalTime toTime, boolean fullDay, Kind kind, Status status,
            boolean confirmed, boolean alreadyConfirmed,
            int affectedPatientCount, List<UUID> affectedAppointmentIds,
            long enqueuedNotificationCount, int newlyEnqueuedCount,
            Instant createdAt, Instant updatedAt) {

        static UnavailabilityConfirmationResponse from(Confirmation confirmation) {
            DoctorUnavailability record = confirmation.unavailability();
            return new UnavailabilityConfirmationResponse(
                    record.id(), record.clinicId(), record.doctorId(), record.unavailableDate(),
                    record.fromTime(), record.toTime(), record.isFullDay(), record.kind(), record.status(),
                    true, confirmation.alreadyConfirmed(),
                    confirmation.affectedAppointmentCount(), confirmation.affectedAppointmentIds(),
                    confirmation.enqueuedNotificationCount(), confirmation.newlyEnqueuedCount(),
                    record.createdAt(), record.updatedAt());
        }
    }

    /**
     * One queued patient notice and its delivery outcome. The recipient
     * phone is included so staff can follow up a {@code FAILED} notice
     * manually; this endpoint is admin-key protected like the rest.
     */
    public record NotificationResponse(
            UUID id, UUID clinicId, UUID unavailabilityId, UUID appointmentId,
            NotificationOutboxRepository.Kind kind, String idempotencyKey, String recipientPhone,
            String doctorName, LocalDate appointmentDate, LocalTime windowStart, LocalTime windowEnd,
            NotificationOutboxRepository.Status status, int attempts,
            Instant nextAttemptAt, Instant sentAt,
            String lastErrorCode, String lastErrorMessage,
            Instant createdAt, Instant updatedAt) {

        static NotificationResponse from(Entry entry) {
            return new NotificationResponse(entry.id(), entry.clinicId(), entry.unavailabilityId(),
                    entry.appointmentId(), entry.kind(), entry.idempotencyKey(),
                    entry.recipientPhone(), entry.doctorName(), entry.appointmentDate(),
                    entry.windowStart(), entry.windowEnd(), entry.status(), entry.attempts(),
                    entry.nextAttemptAt(), entry.sentAt(), entry.lastErrorCode(),
                    entry.lastErrorMessage(), entry.createdAt(), entry.updatedAt());
        }
    }

    @PostMapping
    public ResponseEntity<UnavailabilityPreviewResponse> createPreview(
            @PathVariable UUID clinicId,
            @RequestHeader(value = ACTOR_HEADER, required = false) String actor,
            @Valid @RequestBody CreateUnavailabilityRequest request) {
        Clinic clinic = requireActiveClinic(clinicId);
        if (request.unavailableDate().isBefore(LocalDate.now(clinic.zone()))) {
            throw new IllegalArgumentException(
                    "unavailableDate " + request.unavailableDate() + " is in the past for clinic " + clinicId);
        }
        Preview preview = unavailability.createPreview(clinicId, request.doctorId(),
                request.unavailableDate(), request.fromTime(), request.toTime(),
                request.kind(), request.reasonInternal(), actorOrDefault(actor));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(UnavailabilityPreviewResponse.from(preview));
    }

    @PostMapping("/{unavailabilityId}/preview")
    public UnavailabilityPreviewResponse preview(@PathVariable UUID clinicId,
                                                 @PathVariable UUID unavailabilityId,
                                                 @RequestHeader(value = ACTOR_HEADER, required = false) String actor) {
        requireActiveClinic(clinicId);
        return UnavailabilityPreviewResponse.from(
                unavailability.applyPreview(clinicId, unavailabilityId, actorOrDefault(actor)));
    }

    @PostMapping("/{unavailabilityId}/confirm")
    public UnavailabilityConfirmationResponse confirm(@PathVariable UUID clinicId,
                                                      @PathVariable UUID unavailabilityId,
                                                      @RequestHeader(value = ACTOR_HEADER, required = false) String actor) {
        requireActiveClinic(clinicId);
        return UnavailabilityConfirmationResponse.from(
                unavailability.confirm(clinicId, unavailabilityId, actorOrDefault(actor)));
    }

    /** One audit-trail event (issue #24): ids, actor and counts only. */
    public record AuditEventResponse(UUID id, UnavailabilityAuditRepository.EventType eventType,
                                     String actor, UUID appointmentId, Integer affectedCount,
                                     Instant createdAt) {
        static AuditEventResponse from(AuditEvent event) {
            return new AuditEventResponse(event.id(), event.eventType(), event.actor(),
                    event.appointmentId(), event.affectedCount(), event.createdAt());
        }
    }

    /**
     * Audit view for one unavailability: who created/confirmed it and when,
     * notification totals (from the outbox) and patient-response totals,
     * plus the full event trail oldest first. No internal reason, patient
     * name or phone is exposed here.
     */
    public record AuditResponse(UUID unavailabilityId, String createdBy, Instant createdAt,
                                String confirmedBy, Instant confirmedAt,
                                long noticesQueued, long noticesSent, long noticesFailed,
                                long noticesSkipped, long remindersQueued,
                                long patientsRescheduled, long patientsCancelled,
                                long patientsAwaitingResponse,
                                List<AuditEventResponse> events) {
        static AuditResponse from(UUID id, AuditSummary summary, List<AuditEvent> events) {
            return new AuditResponse(id, summary.createdBy(), summary.createdAt(),
                    summary.confirmedBy(), summary.confirmedAt(),
                    summary.noticesQueued(), summary.noticesSent(), summary.noticesFailed(),
                    summary.noticesSkipped(), summary.remindersQueued(),
                    summary.patientsRescheduled(), summary.patientsCancelled(),
                    summary.patientsAwaitingResponse(),
                    events.stream().map(AuditEventResponse::from).toList());
        }
    }

    @GetMapping("/{unavailabilityId}/audit")
    public AuditResponse audit(@PathVariable UUID clinicId, @PathVariable UUID unavailabilityId) {
        requireActiveClinic(clinicId);
        AuditSummary summary = audit.summary(clinicId, unavailabilityId)
                .orElseThrow(() -> new UnavailabilityNotFoundException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
        return AuditResponse.from(unavailabilityId, summary,
                audit.findByUnavailability(clinicId, unavailabilityId));
    }

    /**
     * Delivery outcomes for one unavailability's notices (initial and
     * reminder), soonest appointment first. {@code ?status=FAILED} lists
     * only the failed/undeliverable notices staff must follow up manually.
     */
    @GetMapping("/{unavailabilityId}/notifications")
    public List<NotificationResponse> notifications(
            @PathVariable UUID clinicId,
            @PathVariable UUID unavailabilityId,
            @RequestParam(required = false) NotificationOutboxRepository.Status status) {
        requireActiveClinic(clinicId);
        unavailabilityRecords.findById(clinicId, unavailabilityId)
                .orElseThrow(() -> new UnavailabilityNotFoundException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
        return outbox.findByUnavailability(clinicId, unavailabilityId, status).stream()
                .map(NotificationResponse::from)
                .toList();
    }

    private Clinic requireActiveClinic(UUID clinicId) {
        return clinics.findActiveById(clinicId)
                .orElseThrow(() -> new ClinicNotFoundException(
                        "clinic " + clinicId + " not found or not active"));
    }

    private static String actorOrDefault(String headerActor) {
        String actor = ClinicPrincipal.actorOr(headerActor);
        if (actor == null || actor.isBlank()) {
            return DEFAULT_ACTOR;
        }
        String trimmed = actor.trim();
        if (trimmed.length() > MAX_ACTOR_LENGTH) {
            throw new IllegalArgumentException(ACTOR_HEADER + " must be at most " + MAX_ACTOR_LENGTH + " characters");
        }
        return trimmed;
    }
}
