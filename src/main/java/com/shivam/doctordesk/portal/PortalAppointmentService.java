package com.shivam.doctordesk.portal;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.common.Fmt;
import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Taken;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.AppointmentRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.AuditEvent;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.AuditEventType;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.ListFilter;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.LockedAppointment;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.PatientRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository.WindowRow;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;

/**
 * Clinic-portal appointment management for reception (issue #34): the
 * day list/search, detail, status transitions, walk-in booking, portal
 * reschedule and the per-doctor/window day view.
 *
 * <p>Tenant and role rules come from the JWT principal (issue #33) and
 * are re-checked here, not only in the controller: the clinic is always
 * {@link ClinicPrincipal#clinicId()} (a body {@code clinic_id} is never
 * read), another clinic's ids answer 404, and a DOCTOR user only ever
 * sees/manages their own doctor's appointments while ADMIN/RECEPTION
 * manage the whole clinic.
 *
 * <p>Seat accounting reuses the booking core: walk-ins go through
 * {@link BookingService#book} (the same atomic {@code takeSeat} path as
 * WhatsApp), a staff cancel returns the seat exactly once under the
 * appointment row lock, and a portal reschedule takes the new seat,
 * cancels the original and returns its seat in one transaction before
 * notifying the patient on WhatsApp. Every staff action writes an
 * audit row in the same transaction.
 */
@Service
public class PortalAppointmentService {

    private static final Logger LOG = LoggerFactory.getLogger(PortalAppointmentService.class);

    static final int MAX_PAGE_SIZE = 100;

    // ---------- API views ----------

    public record PatientView(UUID id, String name, String phone) {
    }

    public record DoctorView(UUID id, String name, String specialization) {
    }

    public record WindowView(UUID id, String code, LocalDate date, LocalTime startTime,
                             LocalTime endTime, int capacity, int bookedCount, int seatsLeft) {
    }

    /**
     * {@code windowStart}/{@code windowEnd}/{@code windowCapacity} are
     * the flat slots-model fields the portal UI reads (issue #35
     * frontend contract), mirroring the nested {@code window}.
     */
    public record AppointmentSummary(UUID id, UUID clinicId, AppointmentStatus status,
                                     AppointmentSource source, Integer queuePosition,
                                     String expectedTimeNote, String notes,
                                     PatientView patient, DoctorView doctor, WindowView window,
                                     LocalTime windowStart, LocalTime windowEnd,
                                     int windowCapacity,
                                     Instant createdAt, Instant updatedAt) {

        static AppointmentSummary from(AppointmentRow row) {
            return new AppointmentSummary(row.id(), row.clinicId(), row.status(), row.source(),
                    row.queuePosition(), row.expectedTimeNote(), row.notes(),
                    new PatientView(row.patientId(), row.patientName(), row.patientPhone()),
                    new DoctorView(row.doctorId(), row.doctorName(), row.specialization()),
                    new WindowView(row.windowId(), row.windowCode(), row.date(), row.startTime(),
                            row.endTime(), row.capacity(), row.bookedCount(), row.seatsLeft()),
                    row.startTime(), row.endTime(), row.capacity(),
                    row.createdAt(), row.updatedAt());
        }
    }

    public record AuditView(UUID id, UUID actorUserId, String actorName, String actorRole,
                            String eventType, AppointmentStatus fromStatus,
                            AppointmentStatus toStatus, String detail, Instant createdAt) {

        static AuditView from(AuditEvent event) {
            return new AuditView(event.id(), event.actorUserId(), event.actorName(),
                    event.actorRole(), event.eventType().name(), event.fromStatus(),
                    event.toStatus(), event.detail(), event.createdAt());
        }
    }

    /** Detail = summary fields plus the staff-action audit trail. */
    public record AppointmentDetail(UUID id, UUID clinicId, AppointmentStatus status,
                                    AppointmentSource source, Integer queuePosition,
                                    String expectedTimeNote, String notes,
                                    PatientView patient, DoctorView doctor, WindowView window,
                                    LocalTime windowStart, LocalTime windowEnd,
                                    int windowCapacity,
                                    Instant createdAt, Instant updatedAt,
                                    List<AuditView> auditTrail) {

        static AppointmentDetail from(AppointmentRow row, List<AuditEvent> trail) {
            AppointmentSummary s = AppointmentSummary.from(row);
            return new AppointmentDetail(s.id(), s.clinicId(), s.status(), s.source(),
                    s.queuePosition(), s.expectedTimeNote(), s.notes(), s.patient(), s.doctor(),
                    s.window(), s.windowStart(), s.windowEnd(), s.windowCapacity(),
                    s.createdAt(), s.updatedAt(),
                    trail.stream().map(AuditView::from).toList());
        }
    }

    public record PageView(List<AppointmentSummary> content, int page, int size,
                           long totalElements, int totalPages) {
    }

    public record WindowDay(UUID id, String code, LocalDate date, LocalTime startTime,
                            LocalTime endTime, int capacity, int bookedCount, int seatsLeft,
                            String status, boolean bookable,
                            List<AppointmentSummary> queue) {
    }

    public record DoctorDay(DoctorView doctor, List<WindowDay> windows) {
    }

    public record DayView(LocalDate date, List<DoctorDay> doctors) {
    }

    /** Walk-in/portal creation; no clinic field by design (token-scoped). */
    public record WalkInCommand(String patientName, String patientPhone, UUID doctorId,
                                UUID windowId, AppointmentSource source, String notes) {
    }

    /**
     * Reschedule outcome: the replacement appointment, the appointment it
     * replaced, and what happened to the WhatsApp notice
     * ({@code SENT} / {@code FAILED} / {@code ALREADY_RECORDED} /
     * {@code SKIPPED_OPTED_OUT} / {@code SKIPPED_CLINIC_INACTIVE}). A
     * failed/skipped notice never undoes the committed move; reception
     * can see it here and inform the patient another way.
     */
    public record RescheduleResponse(AppointmentDetail appointment, UUID previousAppointmentId,
                                     String whatsappNotification) {
    }

    private record RescheduleOutcome(AppointmentDetail detail, AppointmentRow row,
                                     Clinic clinic) {
    }

    private final PortalAppointmentRepository portal;
    private final BookingRepository booking;
    private final BookingService bookingService;
    private final ClinicRepository clinics;
    private final OutboundMessenger outbound;
    private final TransactionTemplate tx;

    public PortalAppointmentService(PortalAppointmentRepository portal, BookingRepository booking,
                                    BookingService bookingService, ClinicRepository clinics,
                                    OutboundMessenger outbound,
                                    PlatformTransactionManager transactionManager) {
        this.portal = portal;
        this.booking = booking;
        this.bookingService = bookingService;
        this.clinics = clinics;
        this.outbound = outbound;
        this.tx = new TransactionTemplate(transactionManager);
    }

    // ---------- reads ----------

    /**
     * Paginated day list. {@code date} defaults to the clinic-local
     * today; a DOCTOR caller is always scoped to their own appointments
     * (asking for another doctor is 403).
     */
    public PageView list(ClinicPrincipal principal, LocalDate date, UUID doctorId,
                         AppointmentStatus status, String search, int page, int size) {
        if (page < 0) {
            throw PortalException.badRequest("page must be 0 or greater.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw PortalException.badRequest("size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        if (search != null && search.length() > 100) {
            throw PortalException.badRequest("search must be at most 100 characters.");
        }
        UUID scopedDoctor = scopedDoctorId(principal, doctorId);
        ListFilter filter = new ListFilter(
                date == null ? clinicToday(principal) : date, scopedDoctor, status, search,
                page, size);
        List<AppointmentSummary> content = portal.list(principal.clinicId(), filter).stream()
                .map(AppointmentSummary::from)
                .toList();
        long total = portal.count(principal.clinicId(), filter);
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new PageView(content, page, size, total, totalPages);
    }

    /** One appointment with patient/doctor/window/queue/source and audit trail. */
    public AppointmentDetail get(ClinicPrincipal principal, UUID appointmentId) {
        AppointmentRow row = portal.findById(principal.clinicId(), appointmentId)
                .orElseThrow(() -> PortalException.notFound(
                        "Appointment not found in this clinic."));
        principal.assertCanManageDoctor(row.doctorId());
        return detailOf(principal.clinicId(), row);
    }

    /**
     * Day view aggregation: per doctor, per window, booked vs capacity
     * with the live queue in order. Doctors without windows that day are
     * omitted; a DOCTOR caller sees only their own day.
     */
    public DayView dayView(ClinicPrincipal principal, LocalDate date, UUID doctorId) {
        UUID scopedDoctor = scopedDoctorId(principal, doctorId);
        LocalDate day = date == null ? clinicToday(principal) : date;
        List<WindowRow> windows = portal.windowsForDay(principal.clinicId(), day, scopedDoctor);
        Map<UUID, DoctorDay> byDoctor = new LinkedHashMap<>();
        Map<UUID, List<WindowDay>> windowsByDoctor = new LinkedHashMap<>();
        for (WindowRow window : windows) {
            List<AppointmentSummary> queue = portal
                    .queueForWindow(principal.clinicId(), window.id()).stream()
                    .map(AppointmentSummary::from)
                    .toList();
            WindowDay windowDay = new WindowDay(window.id(), window.windowCode(), window.date(),
                    window.startTime(), window.endTime(), window.capacity(),
                    window.bookedCount(), window.seatsLeft(), window.status().name(),
                    window.acceptsBookings(), queue);
            windowsByDoctor.computeIfAbsent(window.doctorId(), id -> new ArrayList<>())
                    .add(windowDay);
            byDoctor.putIfAbsent(window.doctorId(), new DoctorDay(
                    new DoctorView(window.doctorId(), window.doctorName(),
                            window.specialization()),
                    List.of()));
        }
        List<DoctorDay> doctors = byDoctor.values().stream()
                .map(doctorDay -> new DoctorDay(doctorDay.doctor(),
                        List.copyOf(windowsByDoctor.get(doctorDay.doctor().id()))))
                .toList();
        return new DayView(day, doctors);
    }

    // ---------- walk-in creation ----------

    /**
     * Add a walk-in (or staff portal booking): patient create-or-match
     * by phone, then the same atomic seat take as a WhatsApp booking.
     * A full/blocked window or a same-day duplicate answers 409 and
     * rolls the whole transaction back, including a just-created
     * patient row, so a failed walk-in leaves no trace.
     */
    @Transactional
    public AppointmentDetail createWalkIn(ClinicPrincipal principal, WalkInCommand command) {
        if (command == null || command.doctorId() == null || command.windowId() == null) {
            throw PortalException.badRequest("doctorId and windowId are required.");
        }
        if (command.patientName() == null || command.patientName().isBlank()) {
            throw PortalException.badRequest("patientName is required.");
        }
        AppointmentSource source = command.source() == null
                ? AppointmentSource.WALK_IN : command.source();
        if (!source.isStaffCreatable()) {
            throw PortalException.badRequest(
                    "source must be WALK_IN or PORTAL for a staff-created appointment.");
        }
        principal.assertCanManageDoctor(command.doctorId());
        Doctor doctor = clinics.findDoctor(principal.clinicId(), command.doctorId())
                .orElseThrow(() -> PortalException.notFound("Doctor not found in this clinic."));
        WindowRow window = requireBookableWindow(principal, command.windowId(),
                command.doctorId());
        requireNotPast(principal, window);
        String phone = normalizePhone(command.patientPhone());
        PatientRow patient = portal.resolveStaffPatient(principal.clinicId(), phone,
                command.patientName());

        BookingService.Result result = bookingService.book(principal.clinicId(), patient.id(),
                doctor.id(), window.id(), doctor.name(), source);
        UUID appointmentId = switch (result) {
            case BookingService.Booked booked -> booked.appointmentId();
            case BookingService.Full full -> throw PortalException.conflict(
                    "This window is full or no longer available.");
            case BookingService.AlreadyBooked already -> throw PortalException.conflict(
                    "This patient already has an appointment with this doctor on "
                            + window.date() + ".");
        };
        if (command.notes() != null && !command.notes().isBlank()) {
            portal.updateNotes(principal.clinicId(), appointmentId, command.notes().strip());
        }
        portal.recordAudit(principal, appointmentId, AuditEventType.CREATED, null,
                AppointmentStatus.BOOKED_EXPECTED, "source=" + source.name());
        return detailOf(principal.clinicId(), requireRow(principal.clinicId(), appointmentId));
    }

    // ---------- status transitions ----------

    /**
     * Move an appointment through the portal state machine
     * ({@link AppointmentStatus#canTransitionTo}). The appointment row
     * lock plus the guarded update make a cancel return its seat
     * exactly once: a double-cancel sees {@code CANCELLED}, fails the
     * state machine with 409, and touches no seat. Completed/no-show
     * keep their seat consumed; an overflow-review cancel returns no
     * seat because overflow never held one through the booking core
     * ({@link AppointmentStatus#isCancellable()}).
     */
    @Transactional
    public AppointmentDetail changeStatus(ClinicPrincipal principal, UUID appointmentId,
                                          AppointmentStatus target) {
        if (target == null || !target.isStaffTarget()) {
            throw PortalException.badRequest(
                    "status must be one of CONFIRMED, COMPLETED, NO_SHOW, CANCELLED.");
        }
        LockedAppointment locked = portal.lockAppointment(principal.clinicId(), appointmentId)
                .orElseThrow(() -> PortalException.notFound(
                        "Appointment not found in this clinic."));
        principal.assertCanManageDoctor(locked.doctorId());
        if (!locked.status().canTransitionTo(target)) {
            throw PortalException.conflict("Cannot move appointment from " + locked.status()
                    + " to " + target + ".");
        }
        if (!portal.updateStatus(principal.clinicId(), appointmentId, locked.status(), target)) {
            throw PortalException.conflict(
                    "Appointment was changed by someone else; reload and try again.");
        }
        if (target == AppointmentStatus.CANCELLED && locked.status().isCancellable()) {
            booking.releaseSeat(locked.windowId());
        }
        portal.recordAudit(principal, appointmentId, AuditEventType.STATUS_CHANGED,
                locked.status(), target, null);
        return detailOf(principal.clinicId(), requireRow(principal.clinicId(), appointmentId));
    }

    // ---------- reschedule ----------

    /**
     * Move an appointment to another window atomically: lock the
     * original, take the replacement seat, cancel the original and
     * return its seat, insert the replacement (keeping the original
     * source and staff note) — all in one transaction, so a full or
     * unavailable target leaves the original appointment and seat
     * exactly as they were. The patient is notified on WhatsApp only
     * after that transaction commits; a notice failure is reported in
     * the response, never rolled into the booking.
     */
    public RescheduleResponse reschedule(ClinicPrincipal principal, UUID appointmentId,
                                         UUID windowId, UUID doctorId) {
        if (windowId == null) {
            throw PortalException.badRequest("windowId is required.");
        }
        RescheduleOutcome outcome = tx.execute(status ->
                doReschedule(principal, appointmentId, windowId, doctorId));
        String notification = notifyRescheduled(outcome);
        return new RescheduleResponse(outcome.detail(), appointmentId, notification);
    }

    private RescheduleOutcome doReschedule(ClinicPrincipal principal, UUID appointmentId,
                                           UUID windowId, UUID doctorId) {
        LockedAppointment original = portal.lockAppointment(principal.clinicId(), appointmentId)
                .orElseThrow(() -> PortalException.notFound(
                        "Appointment not found in this clinic."));
        principal.assertCanManageDoctor(original.doctorId());
        if (!original.status().isPortalReschedulable()) {
            throw PortalException.conflict("An appointment in status " + original.status()
                    + " cannot be rescheduled.");
        }
        if (windowId.equals(original.windowId())) {
            throw PortalException.badRequest(
                    "The appointment is already in this window.");
        }
        WindowRow window = requireBookableWindow(principal, windowId, doctorId);
        requireNotPast(principal, window);
        principal.assertCanManageDoctor(window.doctorId());
        if (booking.hasActiveAppointmentExcluding(original.patientId(), window.doctorId(),
                window.date(), original.id())) {
            throw PortalException.conflict(
                    "This patient already has an appointment with this doctor on "
                            + window.date() + ".");
        }
        Taken taken = booking.takeSeat(principal.clinicId(), window.doctorId(), window.id())
                .orElseThrow(() -> PortalException.conflict(
                        "This window is full or no longer available."));
        if (!portal.updateStatus(principal.clinicId(), original.id(), original.status(),
                AppointmentStatus.CANCELLED)) {
            // Row lock makes this unreachable in one transaction; throwing
            // rolls the replacement seat back with everything else.
            throw PortalException.conflict(
                    "Appointment was changed by someone else; reload and try again.");
        }
        booking.releaseSeat(original.windowId());

        int queuePosition = taken.bookedCount();
        String note = expectedNote(taken, queuePosition);
        UUID replacementId = booking.insertAppointment(principal.clinicId(), window.doctorId(),
                original.patientId(), window.id(), queuePosition, note, original.source());
        if (original.notes() != null && !original.notes().isBlank()) {
            portal.updateNotes(principal.clinicId(), replacementId, original.notes());
        }
        portal.recordAudit(principal, original.id(), AuditEventType.RESCHEDULED,
                original.status(), AppointmentStatus.CANCELLED,
                "newAppointmentId=" + replacementId + ";fromWindowId=" + original.windowId()
                        + ";toWindowId=" + window.id());
        portal.recordAudit(principal, replacementId, AuditEventType.RESCHEDULED,
                original.status(), AppointmentStatus.BOOKED_EXPECTED,
                "previousAppointmentId=" + original.id() + ";fromWindowId="
                        + original.windowId() + ";toWindowId=" + window.id());
        AppointmentRow row = requireRow(principal.clinicId(), replacementId);
        Clinic clinic = clinics.findActiveById(principal.clinicId()).orElse(null);
        return new RescheduleOutcome(detailOf(principal.clinicId(), row), row, clinic);
    }

    /**
     * WhatsApp notice for a committed portal reschedule, through the
     * idempotent outbound path (one message per replacement appointment,
     * however often this is retried). Free-form text, so it only
     * delivers inside Meta's 24-hour customer-service window — the same
     * caveat as password reset; an approved Utility template is the
     * production follow-up (docs/WHATSAPP_TEMPLATES.md). Opted-out
     * patients are never messaged.
     */
    private String notifyRescheduled(RescheduleOutcome outcome) {
        AppointmentRow row = outcome.row();
        if (row.patientOptedOut()) {
            return "SKIPPED_OPTED_OUT";
        }
        if (outcome.clinic() == null) {
            return "SKIPPED_CLINIC_INACTIVE";
        }
        String greeting = row.patientName() == null || row.patientName().isBlank()
                ? "Hello,"
                : "Hello " + row.patientName().strip() + ",";
        String body = greeting + " your appointment at " + outcome.clinic().name()
                + " has been rescheduled to " + row.date().format(Fmt.DATE)
                + ", " + Fmt.window(row.startTime(), row.endTime())
                + " with " + row.doctorName()
                + ". Queue position " + row.queuePosition() + "."
                + (row.expectedTimeNote() == null ? "" : " " + row.expectedTimeNote() + ".")
                + " Reply here if this does not work for you.";
        try {
            return outbound.send(outcome.clinic(), row.patientPhone(),
                    "portal-reschedule:" + row.id(), MessageFactory.text(body))
                    .outcome().name();
        } catch (RuntimeException ex) {
            LOG.warn("Portal reschedule WhatsApp notice failed appointment={} to={}: {}",
                    row.id(), Phone.mask(row.patientPhone()), ex.getMessage());
            return "FAILED";
        }
    }

    // ---------- helpers ----------

    /**
     * The doctor filter a caller may use: ADMIN/RECEPTION any (or none),
     * DOCTOR only their own — asking for another doctor is 403, omitting
     * it still scopes to their own appointments.
     */
    private UUID scopedDoctorId(ClinicPrincipal principal, UUID requestedDoctorId) {
        if (principal.role() != ClinicRole.DOCTOR) {
            return requestedDoctorId;
        }
        principal.assertCanManageDoctor(
                requestedDoctorId == null ? principal.doctorId() : requestedDoctorId);
        return principal.doctorId();
    }

    private LocalDate clinicToday(ClinicPrincipal principal) {
        return clinics.findActiveById(principal.clinicId())
                .map(clinic -> LocalDate.now(clinic.zone()))
                .orElseThrow(() -> PortalException.notFound("Clinic not found."));
    }

    /**
     * Window lookup with portal error semantics: another clinic's (or an
     * unknown) window is 404, a window of a different doctor than the
     * one named is 400, a blocked/unavailable window is 409. Capacity is
     * not checked here — {@code takeSeat} decides that atomically.
     */
    private WindowRow requireBookableWindow(ClinicPrincipal principal, UUID windowId,
                                            UUID doctorId) {
        WindowRow window = portal.findWindow(principal.clinicId(), windowId)
                .orElseThrow(() -> PortalException.notFound(
                        "Slot window not found in this clinic."));
        if (doctorId != null && !doctorId.equals(window.doctorId())) {
            throw PortalException.badRequest(
                    "Slot window does not belong to the given doctor.");
        }
        if (!window.acceptsBookings()) {
            throw PortalException.conflict("This window is not available for booking.");
        }
        return window;
    }

    /** Staff bookings/moves target today or later, clinic-local. */
    private void requireNotPast(ClinicPrincipal principal, WindowRow window) {
        if (window.date().isBefore(clinicToday(principal))) {
            throw PortalException.badRequest(
                    "Cannot book an appointment in a past window (" + window.date() + ").");
        }
    }

    private AppointmentRow requireRow(UUID clinicId, UUID appointmentId) {
        return portal.findById(clinicId, appointmentId)
                .orElseThrow(() -> new IllegalStateException(
                        "appointment vanished inside its own transaction"));
    }

    private AppointmentDetail detailOf(UUID clinicId, AppointmentRow row) {
        return AppointmentDetail.from(row, portal.auditTrail(clinicId, row.id()));
    }

    /** Same expected-time note the booking core computes for a queue position. */
    private static String expectedNote(Taken taken, int queuePosition) {
        long windowMins = Duration.between(taken.start(), taken.end()).toMinutes();
        long perPatient = Math.max(1, windowMins / Math.max(1, taken.capacity()));
        LocalTime expected = taken.start().plusMinutes(perPatient * (queuePosition - 1L));
        return "Expected ~" + expected.format(Fmt.TIME) + " (subject to queue)";
    }

    /**
     * Normalize a staff-typed phone to the E.164 form WhatsApp patients
     * are stored under, so a walk-in matches the same patient's chat
     * record: a bare 10-digit Indian number (or trunk-0 form) gains
     * {@code +91}, anything else keeps its country code.
     */
    static String normalizePhone(String raw) {
        String digits = Phone.digits(raw);
        String normalized;
        if (digits.length() == 10) {
            normalized = "+91" + digits;
        } else if (digits.length() == 11 && digits.startsWith("0")) {
            normalized = "+91" + digits.substring(1);
        } else {
            normalized = "+" + digits;
        }
        if (!normalized.matches("\\+[1-9]\\d{7,14}")) {
            throw PortalException.badRequest("patientPhone is not a valid phone number.");
        }
        return normalized;
    }
}
