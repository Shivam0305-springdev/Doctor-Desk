package com.shivam.doctordesk.portal;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.booking.ScheduleGenerationService;
import com.shivam.doctordesk.booking.UnavailabilityService;
import com.shivam.doctordesk.booking.UnavailabilityService.Confirmation;
import com.shivam.doctordesk.booking.UnavailabilityService.Impact;
import com.shivam.doctordesk.booking.UnavailabilityService.Preview;
import com.shivam.doctordesk.booking.UnavailabilityService.Revocation;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.AppointmentImpact;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.WindowImpact;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUp;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository.PortalDoctor;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.AuditEvent;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.AuditSummary;
import com.shivam.doctordesk.notification.NotificationReminderService;
import com.shivam.doctordesk.portal.PortalScheduleService.GenerationView;

/**
 * Clinic-portal doctor unavailability (issue #36): the JWT-scoped API
 * over the existing unavailability workflow (epic #13, issues
 * #14–#24) — this service adds tenant/role guards and the portal
 * contract only, it does not duplicate the workflow.
 *
 * <p>Tenant and role come from the token (issue #33): the clinic is
 * always {@link ClinicPrincipal#clinicId()}, another clinic's doctor
 * or unavailability id answers 404, ADMIN/RECEPTION manage every
 * doctor of their clinic and a DOCTOR user only their own
 * unavailability (403 otherwise). The guards are re-checked here, not
 * only in the controller.
 *
 * <p>Flow: {@link #previewImpact} is a dry run — reception sees the
 * affected windows and booked patients before anything changes.
 * {@link #create} persists the draft and atomically blocks the
 * windows / marks appointments {@code RESCHEDULE_REQUIRED} (the #20
 * preview semantics), optionally confirming in the same call;
 * {@link #confirm} is the explicit step that queues the patient
 * WhatsApp notices with reschedule/cancel options (#16/#23) — marking
 * leave never silently cancels a patient. {@link #revoke} closes a
 * future record and restores still-future windows; notified patients
 * keep their pending decision and surface on
 * {@link #nonResponders}. Future slot generation skips open records
 * (#22), and a future-dated revoke regenerates windows generation had
 * skipped.
 */
@Service
public class PortalUnavailabilityService {

    static final int MAX_REASON_LENGTH = 1000;

    // ---------- API views ----------

    /** One window an unavailability range overlaps; times clinic-local {@code HH:mm}. */
    public record WindowView(UUID id, LocalDate date, String windowCode,
                             @JsonFormat(pattern = "HH:mm") LocalTime startTime,
                             @JsonFormat(pattern = "HH:mm") LocalTime endTime,
                             @JsonFormat(pattern = "HH:mm") LocalTime start,
                             @JsonFormat(pattern = "HH:mm") LocalTime end,
                             int capacity, int bookedCount, String status,
                             boolean active, boolean available) {

        static WindowView from(WindowImpact window) {
            return new WindowView(window.id(), window.date(), window.windowCode(),
                    window.start(), window.end(), window.start(), window.end(),
                    window.capacity(), window.bookedCount(), window.status(),
                    window.active(), window.available());
        }
    }

    /** One booked patient an unavailability touches (staff list only). */
    public record AppointmentView(UUID appointmentId, UUID windowId, LocalDate date,
                                  String windowCode,
                                  @JsonFormat(pattern = "HH:mm") LocalTime windowStart,
                                  @JsonFormat(pattern = "HH:mm") LocalTime windowEnd,
                                  UUID patientId, String patientName, String patientPhone,
                                  String status, Integer queuePosition) {

        static AppointmentView from(AppointmentImpact appointment) {
            return new AppointmentView(appointment.appointmentId(), appointment.windowId(),
                    appointment.date(), appointment.windowCode(), appointment.windowStart(),
                    appointment.windowEnd(), appointment.patientId(), appointment.patientName(),
                    appointment.patientPhone(), appointment.status(),
                    appointment.queuePosition());
        }
    }

    /**
     * An unavailability as the portal sees it. {@code date}/{@code reason}
     * mirror {@code unavailableDate}/{@code reasonInternal} for the
     * frontend; the reason is staff-only and is never sent to patients.
     * Impact lists/counts are populated on preview/create/confirm/get
     * and are empty/null on list rows. Confirmation fields are set on
     * create-with-confirm and confirm responses.
     */
    public record UnavailabilityView(
            UUID id, UUID clinicId, UUID doctorId, LocalDate unavailableDate, LocalDate date,
            @JsonFormat(pattern = "HH:mm") LocalTime fromTime,
            @JsonFormat(pattern = "HH:mm") LocalTime toTime,
            boolean fullDay, Kind kind, Status status, String reason, String reasonInternal,
            String createdBy, Instant createdAt, Instant updatedAt,
            Integer affectedWindowCount, List<WindowView> affectedWindows,
            Integer affectedPatientCount, Integer affectedAppointmentCount,
            List<AppointmentView> affectedAppointments,
            Integer newlyBlockedWindowCount, Integer newlyMarkedAppointmentCount,
            Boolean confirmed, Boolean alreadyConfirmed,
            Long enqueuedNotificationCount, Integer newlyEnqueuedCount,
            List<String> warnings) {

        static UnavailabilityView of(DoctorUnavailability record, Impact impact,
                                     Integer newlyBlocked, Integer newlyMarked,
                                     Boolean confirmed, Boolean alreadyConfirmed,
                                     Long enqueued, Integer newlyEnqueued,
                                     List<String> warnings) {
            return new UnavailabilityView(record.id(), record.clinicId(), record.doctorId(),
                    record.unavailableDate(), record.unavailableDate(),
                    record.fromTime(), record.toTime(), record.isFullDay(), record.kind(),
                    record.status(), record.reasonInternal(), record.reasonInternal(),
                    record.createdBy(), record.createdAt(), record.updatedAt(),
                    impact == null ? null : impact.affectedWindowCount(),
                    impact == null ? List.of()
                            : impact.windows().stream().map(WindowView::from).toList(),
                    impact == null ? null : impact.affectedAppointmentCount(),
                    impact == null ? null : impact.affectedAppointmentCount(),
                    impact == null ? List.of()
                            : impact.appointments().stream().map(AppointmentView::from).toList(),
                    newlyBlocked, newlyMarked, confirmed, alreadyConfirmed,
                    enqueued, newlyEnqueued, warnings);
        }

        static UnavailabilityView listRow(DoctorUnavailability record) {
            return of(record, null, null, null, null, null, null, null, List.of());
        }
    }

    /** Dry-run impact for a proposed range; {@code id} is null, nothing is saved. */
    public record ImpactView(UUID doctorId, LocalDate unavailableDate, LocalDate date,
                             @JsonFormat(pattern = "HH:mm") LocalTime fromTime,
                             @JsonFormat(pattern = "HH:mm") LocalTime toTime,
                             boolean fullDay, Kind kind,
                             int affectedWindowCount, List<WindowView> affectedWindows,
                             int affectedPatientCount, int affectedAppointmentCount,
                             List<AppointmentView> affectedAppointments,
                             List<String> warnings) {
    }

    /** Revoke outcome; {@code generation} is set when skipped windows were regenerated. */
    public record RevocationView(UnavailabilityView unavailability, boolean revoked,
                                 boolean alreadyRevoked, int restoredWindowCount,
                                 int restoredAppointmentCount, boolean patientsNotified,
                                 GenerationView generation, List<String> warnings) {
    }

    /** One audit-trail event: ids, actor and counts only. */
    public record AuditEventView(UUID id, UnavailabilityAuditRepository.EventType eventType,
                                 String actor, UUID appointmentId, Integer affectedCount,
                                 Instant createdAt) {

        static AuditEventView from(AuditEvent event) {
            return new AuditEventView(event.id(), event.eventType(), event.actor(),
                    event.appointmentId(), event.affectedCount(), event.createdAt());
        }
    }

    /**
     * Audit for one record (issue #36): who marked/confirmed it, when,
     * the staff reason, and how many patients were notified / responded,
     * plus the full event trail oldest first.
     */
    public record AuditView(UUID unavailabilityId, UUID doctorId, String reason,
                            String createdBy, Instant createdAt,
                            String confirmedBy, Instant confirmedAt,
                            long patientsNotified, long noticesQueued, long noticesSent,
                            long noticesFailed, long noticesSkipped, long remindersQueued,
                            long patientsRescheduled, long patientsCancelled,
                            long patientsAwaitingResponse, List<AuditEventView> events) {
    }

    /** One patient reception must contact manually (failed delivery / non-responder). */
    public record NonResponderView(FollowUpReason reason, UUID unavailabilityId,
                                   UUID appointmentId, String appointmentStatus,
                                   Integer queuePosition, UUID patientId, String patientName,
                                   String recipientPhone, UUID doctorId, String doctorName,
                                   LocalDate appointmentDate,
                                   @JsonFormat(pattern = "HH:mm") LocalTime windowStart,
                                   @JsonFormat(pattern = "HH:mm") LocalTime windowEnd,
                                   NotificationOutboxRepository.Status initialNoticeStatus,
                                   Instant initialNoticeSentAt,
                                   NotificationOutboxRepository.Status reminderStatus,
                                   Instant reminderSentAt) {

        static NonResponderView from(FollowUp followUp) {
            return new NonResponderView(followUp.reason(), followUp.unavailabilityId(),
                    followUp.appointmentId(), followUp.appointmentStatus(),
                    followUp.queuePosition(), followUp.patientId(), followUp.patientName(),
                    followUp.recipientPhone(), followUp.doctorId(), followUp.doctorName(),
                    followUp.appointmentDate(), followUp.windowStart(), followUp.windowEnd(),
                    followUp.initialStatus(), followUp.initialSentAt(),
                    followUp.reminderStatus(), followUp.reminderSentAt());
        }
    }

    // ---------- command (no clinic field by design: token-scoped) ----------

    /**
     * Mark-unavailability input. A null {@code fromTime}/{@code toTime}
     * pair (or {@code fullDay=true}) is a full day; a partial range
     * needs both. {@code kind} defaults to {@code LEAVE} for a full day
     * and {@code BREAK} for a partial range. {@code confirm=true}
     * confirms (queues patient notices) in the same call.
     */
    public record Command(LocalDate date, LocalTime fromTime, LocalTime toTime,
                          Boolean fullDay, Kind kind, String reason, Boolean confirm) {
    }

    private record Range(LocalTime fromTime, LocalTime toTime, Kind kind, String reason) {
        boolean fullDay() {
            return fromTime == null;
        }
    }

    private final UnavailabilityService unavailability;
    private final DoctorUnavailabilityRepository records;
    private final PortalScheduleRepository portal;
    private final ClinicRepository clinics;
    private final UnavailabilityAuditRepository audit;
    private final NotificationReminderService reminders;
    private final ScheduleGenerationService generation;
    private final Clock clock;

    public PortalUnavailabilityService(UnavailabilityService unavailability,
                                       DoctorUnavailabilityRepository records,
                                       PortalScheduleRepository portal,
                                       ClinicRepository clinics,
                                       UnavailabilityAuditRepository audit,
                                       NotificationReminderService reminders,
                                       ScheduleGenerationService generation, Clock clock) {
        this.unavailability = Objects.requireNonNull(unavailability, "unavailability");
        this.records = Objects.requireNonNull(records, "records");
        this.portal = Objects.requireNonNull(portal, "portal");
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.reminders = Objects.requireNonNull(reminders, "reminders");
        this.generation = Objects.requireNonNull(generation, "generation");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---------- preview / create / confirm ----------

    /** Dry run: affected windows + booked patients, saves and blocks nothing. */
    public ImpactView previewImpact(ClinicPrincipal principal, UUID doctorId, Command command) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        requireActiveDoctor(principal, doctorId);
        Range range = resolveRange(clinic, command);
        Impact impact = unavailability.previewImpact(clinic.id(), doctorId, command.date(),
                range.fromTime(), range.toTime());
        return new ImpactView(doctorId, command.date(), command.date(),
                range.fromTime(), range.toTime(), range.fullDay(), range.kind(),
                impact.affectedWindowCount(),
                impact.windows().stream().map(WindowView::from).toList(),
                impact.affectedAppointmentCount(), impact.affectedAppointmentCount(),
                impact.appointments().stream().map(AppointmentView::from).toList(),
                impactWarnings(impact));
    }

    /**
     * Marks the doctor unavailable: persists the draft and atomically
     * blocks overlapping windows / marks booked appointments
     * {@code RESCHEDULE_REQUIRED}. With {@code confirm=true} the patient
     * notices are queued in the same call; otherwise staff confirm
     * explicitly after reviewing the returned impact. Either way no
     * appointment is cancelled.
     */
    @Transactional
    public UnavailabilityView create(ClinicPrincipal principal, UUID doctorId, Command command) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        requireActiveDoctor(principal, doctorId);
        Range range = resolveRange(clinic, command);
        Preview preview = unavailability.createPreview(clinic.id(), doctorId, command.date(),
                range.fromTime(), range.toTime(), range.kind(), range.reason(), actor(principal));
        if (Boolean.TRUE.equals(command.confirm())) {
            Confirmation confirmation = unavailability.confirm(clinic.id(),
                    preview.unavailability().id(), actor(principal));
            return confirmationView(confirmation, preview.newlyBlockedWindowCount(),
                    preview.newlyMarkedAppointmentCount());
        }
        Impact impact = unavailability.impactOf(preview.unavailability());
        List<String> warnings = new ArrayList<>(impactWarnings(impact));
        warnings.add("Draft created: windows are blocked and affected appointments are "
                + "RESCHEDULE_REQUIRED, but patients are notified only after "
                + "POST .../unavailability/" + preview.unavailability().id() + "/confirm.");
        return UnavailabilityView.of(preview.unavailability(), impact,
                preview.newlyBlockedWindowCount(), preview.newlyMarkedAppointmentCount(),
                false, false, null, null, warnings);
    }

    /**
     * Re-preview of an existing record: a draft's impact is (re)applied
     * idempotently; a confirmed/notified/closed record returns its
     * current impact read-only.
     */
    @Transactional
    public UnavailabilityView preview(ClinicPrincipal principal, UUID doctorId,
                                      UUID unavailabilityId) {
        DoctorUnavailability record = requireRecord(principal, doctorId, unavailabilityId);
        if (record.status() == Status.DRAFT) {
            Preview preview = unavailability.applyPreview(principal.clinicId(),
                    unavailabilityId, actor(principal));
            return UnavailabilityView.of(preview.unavailability(),
                    unavailability.impactOf(preview.unavailability()),
                    preview.newlyBlockedWindowCount(), preview.newlyMarkedAppointmentCount(),
                    false, false, null, null, List.of());
        }
        return UnavailabilityView.of(record, unavailability.impactOf(record),
                null, null, record.status() != Status.CLOSED, null, null, null, List.of());
    }

    /**
     * Explicit confirmation: queues one WhatsApp notice (reschedule /
     * cancel options) per affected patient and marks the record
     * {@code NOTIFIED}. Idempotent — a repeat returns
     * {@code alreadyConfirmed=true} and queues nothing twice. A revoked
     * (closed) record is 409.
     */
    @Transactional
    public UnavailabilityView confirm(ClinicPrincipal principal, UUID doctorId,
                                      UUID unavailabilityId) {
        requireRecord(principal, doctorId, unavailabilityId);
        Confirmation confirmation;
        try {
            confirmation = unavailability.confirm(principal.clinicId(), unavailabilityId,
                    actor(principal));
        } catch (IllegalStateException e) {
            throw PortalException.conflict(e.getMessage());
        }
        return confirmationView(confirmation, null, null);
    }

    private UnavailabilityView confirmationView(Confirmation confirmation,
                                                Integer newlyBlocked, Integer newlyMarked) {
        List<String> warnings = new ArrayList<>();
        if (confirmation.affectedAppointmentCount() > 0) {
            warnings.add(confirmation.affectedAppointmentCount()
                    + " patient(s) are being notified with reschedule/cancel options; "
                    + "none was cancelled. Non-responders appear on the non-responders list.");
        }
        return UnavailabilityView.of(confirmation.unavailability(),
                unavailability.impactOf(confirmation.unavailability()),
                newlyBlocked, newlyMarked, true, confirmation.alreadyConfirmed(),
                confirmation.enqueuedNotificationCount(), confirmation.newlyEnqueuedCount(),
                warnings);
    }

    // ---------- list / get / audit / non-responders ----------

    /** The doctor's unavailability records, soonest first; filters optional. */
    public List<UnavailabilityView> list(ClinicPrincipal principal, UUID doctorId,
                                         LocalDate from, LocalDate to, Status status) {
        principal.assertCanManageDoctor(doctorId);
        requireClinic(principal);
        requireDoctor(principal, doctorId);
        if (from != null && to != null && from.isAfter(to)) {
            throw PortalException.badRequest("from must not be after to.");
        }
        return records.listForDoctor(principal.clinicId(), doctorId, from, to, status)
                .stream().map(UnavailabilityView::listRow).toList();
    }

    /** One record with its current impact. */
    public UnavailabilityView get(ClinicPrincipal principal, UUID doctorId,
                                  UUID unavailabilityId) {
        DoctorUnavailability record = requireRecord(principal, doctorId, unavailabilityId);
        return UnavailabilityView.of(record, unavailability.impactOf(record),
                null, null, null, null, null, null, List.of());
    }

    /** Who marked/confirmed it, when, the reason, and notification totals. */
    public AuditView audit(ClinicPrincipal principal, UUID doctorId, UUID unavailabilityId) {
        DoctorUnavailability record = requireRecord(principal, doctorId, unavailabilityId);
        AuditSummary summary = audit.summary(principal.clinicId(), unavailabilityId)
                .orElseThrow(() -> PortalException.notFound(
                        "Unavailability not found in this clinic."));
        return new AuditView(unavailabilityId, doctorId, record.reasonInternal(),
                summary.createdBy(), summary.createdAt(),
                summary.confirmedBy(), summary.confirmedAt(),
                summary.noticesQueued(), summary.noticesQueued(), summary.noticesSent(),
                summary.noticesFailed(), summary.noticesSkipped(), summary.remindersQueued(),
                summary.patientsRescheduled(), summary.patientsCancelled(),
                summary.patientsAwaitingResponse(),
                audit.findByUnavailability(principal.clinicId(), unavailabilityId).stream()
                        .map(AuditEventView::from).toList());
    }

    /**
     * Reception's manual-contact list for this record: failed deliveries
     * and patients who have not responded within the reminder delay
     * (issue #18), derived from persisted notice state.
     */
    public List<NonResponderView> nonResponders(ClinicPrincipal principal, UUID doctorId,
                                                UUID unavailabilityId, FollowUpReason reason,
                                                Integer limit) {
        requireRecord(principal, doctorId, unavailabilityId);
        int pageLimit = limit == null ? NotificationReminderService.MAX_FOLLOW_UP_LIMIT : limit;
        if (pageLimit < 1 || pageLimit > NotificationReminderService.MAX_FOLLOW_UP_LIMIT) {
            throw PortalException.badRequest("limit must be between 1 and "
                    + NotificationReminderService.MAX_FOLLOW_UP_LIMIT + ".");
        }
        return reminders.followUps(principal.clinicId(), reason,
                        NotificationReminderService.MAX_FOLLOW_UP_LIMIT).stream()
                .filter(followUp -> followUp.unavailabilityId().equals(unavailabilityId))
                .limit(pageLimit)
                .map(NonResponderView::from)
                .toList();
    }

    // ---------- revoke ----------

    /**
     * Revokes a future unavailability (DELETE): closes the record,
     * restores still-future blocked windows (past windows stay blocked;
     * windows another open record covers stay blocked), undoes a
     * never-notified draft's appointment marking, and — for a future
     * date — regenerates windows generation had skipped while the
     * record was open. Notified patients keep their reschedule/cancel
     * decision. Idempotent; an already-over range is 409.
     */
    @Transactional
    public RevocationView revoke(ClinicPrincipal principal, UUID doctorId,
                                 UUID unavailabilityId) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        DoctorUnavailability record = requireRecord(principal, doctorId, unavailabilityId);
        LocalDate today = LocalDate.now(clock.withZone(clinic.zone()));
        LocalTime now = LocalTime.now(clock.withZone(clinic.zone()));
        Revocation revocation;
        try {
            revocation = unavailability.revoke(clinic.id(), unavailabilityId,
                    actor(principal), today, now);
        } catch (IllegalStateException e) {
            throw PortalException.conflict(e.getMessage());
        }
        List<String> warnings = new ArrayList<>();
        GenerationView generationView = null;
        if (!revocation.alreadyRevoked() && record.unavailableDate().isAfter(today)) {
            generationView = GenerationView.from(clinic.id(), doctorId,
                    generation.horizonDays(), generation.generateDoctor(clinic, doctorId));
            if (generationView.created() > 0) {
                warnings.add(generationView.created()
                        + " window(s) generation had skipped for this leave were regenerated.");
            }
        }
        if (revocation.patientsNotified()) {
            warnings.add("Patients were already notified: their appointments stay "
                    + "RESCHEDULE_REQUIRED until they reschedule/cancel or reception "
                    + "follows up (non-responders list).");
        }
        if (revocation.restoredAppointmentCount() > 0) {
            warnings.add(revocation.restoredAppointmentCount()
                    + " appointment(s) the un-notified draft had marked were put back "
                    + "to BOOKED_EXPECTED.");
        }
        return new RevocationView(
                UnavailabilityView.of(revocation.unavailability(),
                        unavailability.impactOf(revocation.unavailability()),
                        null, null, null, null, null, null, List.of()),
                true, revocation.alreadyRevoked(), revocation.restoredWindowCount(),
                revocation.restoredAppointmentCount(), revocation.patientsNotified(),
                generationView, warnings);
    }

    // ---------- shared guards / validation ----------

    private Clinic requireClinic(ClinicPrincipal principal) {
        return clinics.findActiveById(principal.clinicId())
                .orElseThrow(() -> PortalException.notFound("Clinic not found."));
    }

    private PortalDoctor requireDoctor(ClinicPrincipal principal, UUID doctorId) {
        if (doctorId == null) {
            throw PortalException.notFound("Doctor not found in this clinic.");
        }
        return portal.findDoctor(principal.clinicId(), doctorId)
                .orElseThrow(() -> PortalException.notFound(
                        "Doctor not found in this clinic."));
    }

    private PortalDoctor requireActiveDoctor(ClinicPrincipal principal, UUID doctorId) {
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        if (!doctor.active()) {
            throw PortalException.conflict(
                    "Doctor is inactive; reactivate the doctor before marking unavailability.");
        }
        return doctor;
    }

    /** Record of this doctor in the caller's clinic; anything else is 404. */
    private DoctorUnavailability requireRecord(ClinicPrincipal principal, UUID doctorId,
                                               UUID unavailabilityId) {
        principal.assertCanManageDoctor(doctorId);
        requireClinic(principal);
        requireDoctor(principal, doctorId);
        DoctorUnavailability record = records.findById(principal.clinicId(), unavailabilityId)
                .orElseThrow(() -> PortalException.notFound(
                        "Unavailability not found in this clinic."));
        if (!record.doctorId().equals(doctorId)) {
            throw PortalException.notFound("Unavailability not found in this clinic.");
        }
        return record;
    }

    private Range resolveRange(Clinic clinic, Command command) {
        if (command == null || command.date() == null) {
            throw PortalException.badRequest("date is required.");
        }
        LocalDate today = LocalDate.now(clock.withZone(clinic.zone()));
        if (command.date().isBefore(today)) {
            throw PortalException.badRequest(
                    "date " + command.date() + " is in the past for this clinic.");
        }
        LocalTime from = command.fromTime();
        LocalTime to = command.toTime();
        if (Boolean.TRUE.equals(command.fullDay())) {
            if (from != null || to != null) {
                throw PortalException.badRequest(
                        "fullDay=true cannot be combined with fromTime/toTime.");
            }
        } else if ((from == null) != (to == null)) {
            throw PortalException.badRequest(
                    "fromTime and toTime must both be set for a partial range, "
                            + "or both omitted (full day).");
        } else if (from != null && !from.isBefore(to)) {
            throw PortalException.badRequest("fromTime must be before toTime.");
        }
        if (from != null && command.date().equals(today)
                && !to.isAfter(LocalTime.now(clock.withZone(clinic.zone())))) {
            throw PortalException.badRequest(
                    "That time range today has already ended for this clinic.");
        }
        Kind kind = command.kind() != null ? command.kind()
                : from == null ? Kind.LEAVE : Kind.BREAK;
        String reason = command.reason() == null || command.reason().isBlank()
                ? null : command.reason().trim();
        if (reason != null && reason.length() > MAX_REASON_LENGTH) {
            throw PortalException.badRequest(
                    "reason must be at most " + MAX_REASON_LENGTH + " characters.");
        }
        return new Range(from, to, kind, reason);
    }

    private static List<String> impactWarnings(Impact impact) {
        if (impact.affectedAppointmentCount() == 0) {
            return List.of("No booked appointments are affected.");
        }
        return List.of(impact.affectedAppointmentCount()
                + " booked patient(s) will be marked RESCHEDULE_REQUIRED and, on "
                + "confirmation, notified with reschedule/cancel options. "
                + "No patient is cancelled.");
    }

    private static String actor(ClinicPrincipal principal) {
        return principal.name() == null || principal.name().isBlank()
                ? principal.userId().toString() : principal.name();
    }
}
