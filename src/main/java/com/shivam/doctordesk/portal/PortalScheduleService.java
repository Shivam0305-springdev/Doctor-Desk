package com.shivam.doctordesk.portal;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.booking.DoctorScheduleService;
import com.shivam.doctordesk.booking.DoctorScheduleService.ScheduleReplacement;
import com.shivam.doctordesk.booking.DoctorScheduleService.TemplateChange;
import com.shivam.doctordesk.booking.DoctorScheduleService.TemplateSpec;
import com.shivam.doctordesk.booking.ScheduleGenerationService;
import com.shivam.doctordesk.booking.ScheduleGenerationService.GenerationSummary;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ScheduleTemplate;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository.LiveBooking;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository.PortalDoctor;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository.PortalSlot;

/**
 * Clinic-portal doctor, schedule and slot-window management (issue #35):
 * clinics onboard doctors and edit their weekly schedule themselves
 * instead of seed SQL, and the generated windows become bookable on
 * WhatsApp without developer help.
 *
 * <p>Tenant and role rules come from the JWT principal (issue #33) and
 * are re-checked here, not only in the controllers: the clinic is always
 * {@link ClinicPrincipal#clinicId()} (a body {@code clinic_id} is never
 * read), another clinic's ids answer 404, ADMIN/RECEPTION manage every
 * doctor of their clinic and a DOCTOR user only their own doctor record,
 * schedule and slots (403 otherwise). Creating/deleting a doctor and
 * clinic settings are ADMIN/RECEPTION (clinic settings ADMIN) only.
 *
 * <p>Capacity derivation (frontend contract): a doctor's
 * {@code consultMins} is the source of truth — a schedule window's
 * capacity defaults to {@code floor(windowMinutes / consultMins)}
 * unless staff explicitly override {@code capacity} for that window.
 * A new doctor's {@code consultMins} defaults to the clinic
 * {@code slotDurationMins}.
 *
 * <p>No schedule edit silently breaks existing bookings: template
 * changes reconcile future <em>unbooked</em> windows only (issue #32),
 * booked windows keep their times/capacity and are reported in the
 * impact preview/warnings with the affected bookings; a slot capacity
 * shrink below the booked count is rejected (409); closing a window
 * with live bookings requires {@code acknowledgeBookings} and returns
 * the affected bookings. A staff capacity/close decision on one window
 * is a manual override generation will not undo (migration V16) until
 * staff hand it back with {@code resetToTemplate}.
 */
@Service
public class PortalScheduleService {

    static final int MAX_SLOT_RANGE_DAYS = 62;
    static final int MAX_CONSULT_MINS = 240;

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    // ---------- API views ----------

    /**
     * Doctor as the portal sees it. Both specialization spellings are
     * sent (the issue/frontend use {@code specialisation}, the schema
     * {@code specialization}); {@code warnings} is populated on mutation
     * responses (e.g. future bookings kept when deactivating).
     */
    public record DoctorView(UUID id, UUID clinicId, String name, String specialization,
                             String specialisation, int consultMins, boolean active,
                             Instant createdAt, Instant updatedAt, List<String> warnings) {

        static DoctorView from(PortalDoctor doctor) {
            return from(doctor, List.of());
        }

        static DoctorView from(PortalDoctor doctor, List<String> warnings) {
            return new DoctorView(doctor.id(), doctor.clinicId(), doctor.name(),
                    doctor.specialization(), doctor.specialization(), doctor.consultMins(),
                    doctor.active(), doctor.createdAt(), doctor.updatedAt(), warnings);
        }
    }

    /**
     * Clinic settings the portal may read; {@code slotDurationMins} is the
     * default consult length. Issue #38 adds the patient-facing profile
     * (display name, address, city, contact, consultation fee, services,
     * FAQ) and its {@code profileVersion} — the ETag source for the AI
     * service context. The five-field constructor is the issue #35 shape,
     * kept for schedule-only callers.
     */
    public record ClinicView(UUID id, String name, String timezone, String displayPhone,
                             int slotDurationMins, String displayName, String address,
                             String city, String contactPhone, String contactEmail,
                             Long consultationFeePaise, List<String> services,
                             List<PortalDirectoryService.FaqEntry> faq, long profileVersion,
                             Instant profileUpdatedAt) {

        public ClinicView(UUID id, String name, String timezone, String displayPhone,
                          int slotDurationMins) {
            this(id, name, timezone, displayPhone, slotDurationMins, name, null, null,
                    null, null, null, List.of(), List.of(), 1L, null);
        }

        static ClinicView from(Clinic clinic) {
            return new ClinicView(clinic.id(), clinic.name(), clinic.zone().getId(),
                    clinic.displayPhone(), clinic.slotMins());
        }
    }

    /**
     * One weekly-template window. Times are clinic-local {@code HH:mm};
     * {@code start}/{@code end} mirror {@code startTime}/{@code endTime}
     * for the frontend slots model. {@code derivedCapacity} is
     * {@code floor(windowMinutes / consultMins)} so the UI can show when
     * {@code capacity} is an explicit override.
     */
    public record TemplateView(UUID id, UUID doctorId, DayOfWeek dayOfWeek, String windowCode,
                               @JsonFormat(pattern = "HH:mm") LocalTime startTime,
                               @JsonFormat(pattern = "HH:mm") LocalTime endTime,
                               @JsonFormat(pattern = "HH:mm") LocalTime start,
                               @JsonFormat(pattern = "HH:mm") LocalTime end,
                               int capacity, int derivedCapacity,
                               LocalDate effectiveFrom, LocalDate effectiveTo, boolean active) {

        static TemplateView from(ScheduleTemplate template, int consultMins) {
            return new TemplateView(template.id(), template.doctorId(), template.dayOfWeek(),
                    template.windowCode(), template.startTime(), template.endTime(),
                    template.startTime(), template.endTime(), template.capacity(),
                    deriveCapacity(template.startTime(), template.endTime(), consultMins),
                    template.effectiveFrom(), template.effectiveTo(), template.active());
        }
    }

    /** Generation counts returned with schedule mutations and manual runs. */
    public record GenerationView(UUID clinicId, UUID doctorId, Integer horizonDays,
                                 int clinics, int doctors, int created, int updated,
                                 int cancelled, int skippedUnavailable, int skippedHoliday,
                                 int existing, int failures, long durationMillis) {

        static GenerationView from(UUID clinicId, UUID doctorId, Integer horizonDays,
                                   GenerationSummary summary) {
            return new GenerationView(clinicId, doctorId, horizonDays, summary.clinics(),
                    summary.doctors(), summary.created(), summary.updated(), summary.cancelled(),
                    summary.skippedUnavailable(), summary.skippedHoliday(), summary.existing(),
                    summary.failures(), summary.durationMillis());
        }
    }

    /** A live booking a schedule/slot change touches; staff may need to move these patients. */
    public record AffectedBookingView(UUID appointmentId, UUID windowId, LocalDate date,
                                      String windowCode,
                                      @JsonFormat(pattern = "HH:mm") LocalTime windowStart,
                                      @JsonFormat(pattern = "HH:mm") LocalTime windowEnd,
                                      String patientName, String patientPhone, String status,
                                      Integer queuePosition) {

        static AffectedBookingView from(LiveBooking booking) {
            return new AffectedBookingView(booking.appointmentId(), booking.windowId(),
                    booking.date(), booking.windowCode(), booking.windowStart(),
                    booking.windowEnd(), booking.patientName(), booking.patientPhone(),
                    booking.status(), booking.queuePosition());
        }
    }

    /**
     * One future window a proposed schedule would change. {@code change}
     * is {@code CREATED} / {@code UPDATED} / {@code CANCELLED} /
     * {@code KEPT_BOOKED} (booked, so the old window stands) /
     * {@code KEPT_MANUAL_OVERRIDE} / {@code KEPT_BLOCKED}.
     * {@code proposed*} fields carry the new shape when there is one.
     */
    public record AffectedWindowView(UUID windowId, LocalDate date, String windowCode,
                                     @JsonFormat(pattern = "HH:mm") LocalTime start,
                                     @JsonFormat(pattern = "HH:mm") LocalTime end,
                                     Integer capacity, int bookedCount, String change,
                                     @JsonFormat(pattern = "HH:mm") LocalTime proposedStart,
                                     @JsonFormat(pattern = "HH:mm") LocalTime proposedEnd,
                                     Integer proposedCapacity, String detail) {
    }

    /** Template-change impact preview over the generation horizon. */
    public record ImpactView(LocalDate from, LocalDate to, int created, int updated,
                             int cancelled, int keptBooked, int keptManualOverride,
                             int skippedHoliday, int skippedUnavailable, int unchanged,
                             List<AffectedWindowView> affectedWindows,
                             List<AffectedBookingView> affectedBookings,
                             List<String> warnings) {
    }

    /** A doctor's schedule; {@code generation}/{@code impact} are set on mutation responses. */
    public record ScheduleView(UUID doctorId, int consultMins, List<TemplateView> templates,
                               GenerationView generation, ImpactView impact,
                               List<String> warnings) {
    }

    /** One granular template mutation plus the generation it triggered. */
    public record TemplateChangeView(TemplateView template, GenerationView generation,
                                     List<String> warnings) {
    }

    /**
     * One generated slot window with booked/capacity. Times are
     * clinic-local {@code HH:mm} ({@code start}/{@code end} mirror
     * {@code startTime}/{@code endTime}); {@code closed} is the staff
     * shorthand for not bookable by status.
     */
    public record SlotView(UUID id, UUID clinicId, UUID doctorId, String doctorName,
                           LocalDate date, String windowCode,
                           @JsonFormat(pattern = "HH:mm") LocalTime startTime,
                           @JsonFormat(pattern = "HH:mm") LocalTime endTime,
                           @JsonFormat(pattern = "HH:mm") LocalTime start,
                           @JsonFormat(pattern = "HH:mm") LocalTime end,
                           int capacity, int bookedCount, int seatsLeft, int consultMins,
                           String status, boolean active, boolean available, boolean closed,
                           boolean bookable, boolean manualOverride, UUID scheduleTemplateId) {

        static SlotView from(PortalSlot slot) {
            return new SlotView(slot.id(), slot.clinicId(), slot.doctorId(), slot.doctorName(),
                    slot.date(), slot.windowCode(), slot.start(), slot.end(),
                    slot.start(), slot.end(), slot.capacity(), slot.bookedCount(),
                    slot.seatsLeft(), slot.consultMins(), slot.status(), slot.active(),
                    slot.available(), !slot.available(), slot.bookable(), slot.manualOverride(),
                    slot.scheduleTemplateId());
        }
    }

    /** A slot patch outcome: the window, what staff should know, bookings touched. */
    public record SlotChangeView(SlotView slot, List<String> warnings,
                                 List<AffectedBookingView> affectedBookings) {
    }

    // ---------- commands (no clinic field by design: token-scoped) ----------

    public record DoctorCommand(String name, String specialization, Integer consultMins,
                                Boolean active) {
    }

    /** Partial doctor edit; null fields keep their current values. */
    public record DoctorPatch(String name, String specialization, Integer consultMins,
                              Boolean active) {
    }

    public record ClinicPatch(String name, Integer slotDurationMins) {
    }

    /**
     * One proposed template window. {@code windowCode} may be omitted
     * (derived as e.g. {@code MON_1000_1100}); {@code capacity} may be
     * omitted (derived from {@code consultMins}); effective dates fall
     * back to the schedule-level ones, then to clinic today/open-ended.
     */
    public record TemplateCommand(UUID id, DayOfWeek dayOfWeek, String windowCode,
                                  LocalTime startTime, LocalTime endTime, Integer capacity,
                                  LocalDate effectiveFrom, LocalDate effectiveTo,
                                  Boolean active) {
    }

    /** Whole-week schedule replacement / preview input. */
    public record ScheduleCommand(Integer consultMins, LocalDate effectiveFrom,
                                  LocalDate effectiveTo, List<TemplateCommand> templates) {
    }

    /** Single-template create/edit input (granular CRUD). */
    public record SingleTemplateCommand(Integer consultMins, DayOfWeek dayOfWeek,
                                        String windowCode, LocalTime startTime, LocalTime endTime,
                                        Integer capacity, LocalDate effectiveFrom,
                                        LocalDate effectiveTo, Boolean active) {
    }

    /**
     * Slot patch: {@code capacity} and/or {@code closed}, or
     * {@code resetToTemplate} alone. Closing with live bookings needs
     * {@code acknowledgeBookings=true}.
     */
    public record SlotPatch(Integer capacity, Boolean closed, Boolean acknowledgeBookings,
                            Boolean resetToTemplate) {
    }

    private final PortalScheduleRepository portal;
    private final ClinicRepository clinics;
    private final DoctorScheduleRepository schedules;
    private final DoctorScheduleService scheduleService;
    private final ScheduleGenerationService generation;
    private final DoctorUnavailabilityRepository unavailability;
    private final Clock clock;

    public PortalScheduleService(PortalScheduleRepository portal, ClinicRepository clinics,
                                 DoctorScheduleRepository schedules,
                                 DoctorScheduleService scheduleService,
                                 ScheduleGenerationService generation,
                                 DoctorUnavailabilityRepository unavailability, Clock clock) {
        this.portal = Objects.requireNonNull(portal, "portal");
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.schedules = Objects.requireNonNull(schedules, "schedules");
        this.scheduleService = Objects.requireNonNull(scheduleService, "scheduleService");
        this.generation = Objects.requireNonNull(generation, "generation");
        this.unavailability = Objects.requireNonNull(unavailability, "unavailability");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---------- clinic settings ----------

    public ClinicView getClinic(ClinicPrincipal principal) {
        return ClinicView.from(requireClinic(principal));
    }

    /** Clinic settings are ADMIN-only; slot length is the new-doctor consult default. */
    @Transactional
    public ClinicView patchClinic(ClinicPrincipal principal, ClinicPatch patch) {
        principal.requireRole(ClinicRole.ADMIN);
        Clinic clinic = requireClinic(principal);
        if (patch.name() == null && patch.slotDurationMins() == null) {
            throw PortalException.badRequest("Nothing to update: send name and/or slotDurationMins.");
        }
        if (patch.slotDurationMins() != null) {
            requireConsultMins(patch.slotDurationMins(), "slotDurationMins");
            portal.updateClinicSlotDurationMins(clinic.id(), patch.slotDurationMins());
        }
        if (patch.name() != null) {
            portal.updateClinicName(clinic.id(), requireName(patch.name(), "Clinic name"));
        }
        return ClinicView.from(requireClinic(principal));
    }

    // ---------- doctors ----------

    /** All doctors of the clinic; a DOCTOR user sees only their own record. */
    public List<DoctorView> listDoctors(ClinicPrincipal principal, boolean activeOnly) {
        requireClinic(principal);
        List<PortalDoctor> doctors = portal.listDoctors(principal.clinicId(), activeOnly);
        if (principal.role() == ClinicRole.DOCTOR) {
            doctors = doctors.stream()
                    .filter(doctor -> doctor.id().equals(principal.doctorId()))
                    .toList();
        }
        return doctors.stream().map(DoctorView::from).toList();
    }

    public DoctorView getDoctor(ClinicPrincipal principal, UUID doctorId) {
        principal.assertCanManageDoctor(doctorId);
        return DoctorView.from(requireDoctor(principal, doctorId));
    }

    /** Onboards a doctor; consult length defaults to the clinic slot length. */
    @Transactional
    public DoctorView createDoctor(ClinicPrincipal principal, DoctorCommand command) {
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
        Clinic clinic = requireClinic(principal);
        String name = requireName(command.name(), "Doctor name");
        int consultMins = command.consultMins() == null
                ? clinic.slotMins()
                : requireConsultMins(command.consultMins(), "consultMins");
        PortalDoctor saved = portal.insertDoctor(clinic.id(), name,
                trimmedOrNull(command.specialization(), 100, "specialization"),
                consultMins, command.active() == null || command.active());
        return DoctorView.from(saved, List.of(
                "Doctor created with no schedule yet: PUT /api/doctors/" + saved.id()
                        + "/schedule to make bookable slots."));
    }

    /**
     * Partial doctor edit. Deactivating cancels generated unbooked
     * future windows (booked ones stand and are warned about);
     * reactivating regenerates from the stored schedule. A consult
     * length change does not rewrite existing template capacities —
     * re-PUT the schedule to re-derive them.
     */
    @Transactional
    public DoctorView updateDoctor(ClinicPrincipal principal, UUID doctorId, DoctorPatch patch) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor existing = requireDoctor(principal, doctorId);
        if (patch.active() != null && patch.active() != existing.active()
                && principal.role() == ClinicRole.DOCTOR) {
            throw AuthException.forbidden(
                    "Doctors cannot activate or deactivate their own record; ask reception.");
        }
        PortalDoctor updated = new PortalDoctor(existing.id(), existing.clinicId(),
                patch.name() == null ? existing.name() : requireName(patch.name(), "Doctor name"),
                patch.specialization() == null ? existing.specialization()
                        : trimmedOrNull(patch.specialization(), 100, "specialization"),
                patch.consultMins() == null ? existing.consultMins()
                        : requireConsultMins(patch.consultMins(), "consultMins"),
                patch.active() == null ? existing.active() : patch.active(),
                existing.createdAt(), existing.updatedAt());
        portal.updateDoctor(updated);
        List<String> warnings = new ArrayList<>();
        if (updated.active() != existing.active()) {
            generation.generateDoctor(clinic, doctorId);
            if (!updated.active()) {
                warnings.addAll(futureBookingWarnings(principal, doctorId,
                        "Doctor deactivated: generated unbooked future windows were cancelled, "
                                + "but booked windows stand."));
            } else {
                warnings.add("Doctor reactivated: bookable windows were regenerated "
                        + "from the stored schedule.");
            }
        }
        if (updated.consultMins() != existing.consultMins()) {
            warnings.add("consultMins changed to " + updated.consultMins()
                    + ": existing template capacities are unchanged until the schedule "
                    + "is saved again (PUT /api/doctors/" + doctorId + "/schedule).");
        }
        return DoctorView.from(requireDoctor(principal, doctorId), warnings);
    }

    /** Soft delete: deactivate, cancel unbooked future windows, keep history/bookings. */
    @Transactional
    public DoctorView deleteDoctor(ClinicPrincipal principal, UUID doctorId) {
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
        PortalDoctor existing = requireDoctor(principal, doctorId);
        if (!existing.active()) {
            return DoctorView.from(existing, List.of("Doctor is already inactive."));
        }
        return updateDoctor(principal, doctorId,
                new DoctorPatch(null, null, null, false));
    }

    private List<String> futureBookingWarnings(ClinicPrincipal principal, UUID doctorId,
                                               String prefix) {
        Clinic clinic = requireClinic(principal);
        LocalDate today = clinicToday(clinic);
        List<LiveBooking> bookings = portal.liveBookings(principal.clinicId(), doctorId,
                today, today.plusDays(90));
        if (bookings.isEmpty()) {
            return List.of(prefix);
        }
        return List.of(prefix + " " + bookings.size()
                + " live booking(s) from today still need staff action (reschedule or cancel).");
    }

    // ---------- schedule (weekly template) ----------

    /**
     * The doctor's active weekly template, Monday-first by start time.
     * Retired (deactivated) templates are history and not returned;
     * future effective-dated templates are active and included.
     */
    public ScheduleView getSchedule(ClinicPrincipal principal, UUID doctorId) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        List<TemplateView> templates = schedules.listTemplates(clinic.id(), doctorId, true)
                .stream()
                .map(template -> TemplateView.from(template, doctor.consultMins()))
                .toList();
        return new ScheduleView(doctorId, doctor.consultMins(), templates, null, null, List.of());
    }

    /**
     * Impact preview for a proposed whole-week schedule: which future
     * windows (generation horizon) would be created/updated/cancelled,
     * which booked or manually overridden windows would stand as they
     * are, and which live bookings sit in windows the new schedule no
     * longer offers. Validates exactly like the save; mutates nothing.
     */
    public ImpactView previewSchedule(ClinicPrincipal principal, UUID doctorId,
                                      ScheduleCommand command) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        ProposedSchedule proposed = propose(clinic, doctor, command);
        return computeImpact(clinic, doctor, proposed);
    }

    /**
     * Saves a whole-week schedule: persists {@code consultMins} when
     * sent, derives each window's capacity from it unless explicitly
     * overridden, replaces the template set (overlap-validated, split
     * shifts supported, effective dates honoured) and reconciles
     * future unbooked windows immediately. The response carries the
     * pre-save impact and warnings, so booked windows that stand
     * against the new template are never a silent surprise.
     */
    @Transactional
    public ScheduleView replaceSchedule(ClinicPrincipal principal, UUID doctorId,
                                        ScheduleCommand command) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        ProposedSchedule proposed = propose(clinic, doctor, command);
        ImpactView impact = computeImpact(clinic, doctor, proposed);
        if (proposed.consultMins() != doctor.consultMins()) {
            portal.updateConsultMins(clinic.id(), doctorId, proposed.consultMins());
        }
        ScheduleReplacement replacement = scheduleService.replaceDoctorTemplates(
                clinic, doctorId, proposed.specs());
        List<String> warnings = new ArrayList<>(impact.warnings());
        if (!doctor.active()) {
            warnings.add("Doctor is inactive: the schedule is saved but no bookable "
                    + "windows are generated until the doctor is reactivated.");
        }
        if (replacement.deactivatedTemplates() > 0) {
            warnings.add(replacement.deactivatedTemplates()
                    + " existing template(s) not in the submitted schedule were deactivated.");
        }
        List<TemplateView> templates = schedules.listTemplates(clinic.id(), doctorId, true)
                .stream()
                .map(template -> TemplateView.from(template, proposed.consultMins()))
                .toList();
        return new ScheduleView(doctorId, proposed.consultMins(), templates,
                GenerationView.from(clinic.id(), doctorId, generation.horizonDays(),
                        replacement.generation()),
                impact, warnings);
    }

    /** Creates one template window (granular CRUD) via the #32 service. */
    @Transactional
    public TemplateChangeView createTemplate(ClinicPrincipal principal, UUID doctorId,
                                             SingleTemplateCommand command) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        int consultMins = resolveConsultMins(doctor, command.consultMins());
        TemplateSpec spec = resolveSpec(clinic, consultMins, new TemplateCommand(null,
                command.dayOfWeek(), command.windowCode(), command.startTime(), command.endTime(),
                command.capacity(), command.effectiveFrom(), command.effectiveTo(),
                command.active()), null, null);
        if (consultMins != doctor.consultMins()) {
            portal.updateConsultMins(clinic.id(), doctorId, consultMins);
        }
        TemplateChange change = scheduleService.createTemplate(clinic, doctorId, spec.dayOfWeek(),
                spec.windowCode(), spec.startTime(), spec.endTime(), spec.capacity(),
                spec.effectiveFrom(), spec.effectiveTo(), spec.active());
        return templateChangeView(clinic, doctorId, consultMins, change);
    }

    /** Replaces one template window's editable fields (granular CRUD). */
    @Transactional
    public TemplateChangeView updateTemplate(ClinicPrincipal principal, UUID doctorId,
                                             UUID templateId, SingleTemplateCommand command) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        ScheduleTemplate existing = requireTemplateOfDoctor(clinic, doctorId, templateId);
        int consultMins = resolveConsultMins(doctor, command.consultMins());
        // Partial-friendly: omitted fields keep the stored template's values.
        TemplateSpec spec = resolveSpec(clinic, consultMins, new TemplateCommand(templateId,
                command.dayOfWeek() == null ? existing.dayOfWeek() : command.dayOfWeek(),
                command.windowCode() == null ? existing.windowCode() : command.windowCode(),
                command.startTime() == null ? existing.startTime() : command.startTime(),
                command.endTime() == null ? existing.endTime() : command.endTime(),
                // Keep the stored capacity unless staff send a new one or a
                // new consultMins to re-derive it from.
                command.capacity() != null ? command.capacity()
                        : command.consultMins() != null ? null : existing.capacity(),
                command.effectiveFrom() == null ? existing.effectiveFrom()
                        : command.effectiveFrom(),
                command.effectiveTo() == null ? existing.effectiveTo() : command.effectiveTo(),
                command.active() == null ? existing.active() : command.active()), null, null);
        if (consultMins != doctor.consultMins()) {
            portal.updateConsultMins(clinic.id(), doctorId, consultMins);
        }
        TemplateChange change = scheduleService.updateTemplate(clinic, templateId,
                spec.dayOfWeek(), spec.windowCode(), spec.startTime(), spec.endTime(),
                spec.capacity(), spec.effectiveFrom(), spec.effectiveTo(), spec.active());
        return templateChangeView(clinic, doctorId, consultMins, change);
    }

    /** Deactivates one template window; booked windows stand (warned). */
    @Transactional
    public TemplateChangeView deleteTemplate(ClinicPrincipal principal, UUID doctorId,
                                             UUID templateId) {
        principal.assertCanManageDoctor(doctorId);
        Clinic clinic = requireClinic(principal);
        PortalDoctor doctor = requireDoctor(principal, doctorId);
        requireTemplateOfDoctor(clinic, doctorId, templateId);
        TemplateChange change = scheduleService.deactivateTemplate(clinic, templateId);
        return templateChangeView(clinic, doctorId, doctor.consultMins(), change);
    }

    private TemplateChangeView templateChangeView(Clinic clinic, UUID doctorId, int consultMins,
                                                  TemplateChange change) {
        List<String> warnings = new ArrayList<>();
        LocalDate today = clinicToday(clinic);
        List<LiveBooking> bookings = portal.liveBookings(clinic.id(), doctorId,
                today, today.plusDays(generation.horizonDays()));
        if (!bookings.isEmpty()) {
            warnings.add(bookings.size() + " live booking(s) in the generation horizon: "
                    + "booked windows keep their times/capacity and were not modified.");
        }
        return new TemplateChangeView(TemplateView.from(change.template(), consultMins),
                GenerationView.from(clinic.id(), doctorId, generation.horizonDays(),
                        change.generation()),
                warnings);
    }

    private ScheduleTemplate requireTemplateOfDoctor(Clinic clinic, UUID doctorId,
                                                     UUID templateId) {
        ScheduleTemplate template = schedules.findTemplate(clinic.id(), templateId)
                .orElseThrow(() -> PortalException.notFound(
                        "Schedule template not found in this clinic."));
        if (!template.doctorId().equals(doctorId)) {
            throw PortalException.notFound(
                    "Schedule template not found for this doctor.");
        }
        return template;
    }

    // ---------- slots ----------

    /**
     * Generated windows with booked/capacity. {@code doctorId} optional
     * (whole clinic; a DOCTOR user is scoped to their own), {@code from}
     * defaults to clinic today, {@code to} to the generation horizon.
     */
    public List<SlotView> listSlots(ClinicPrincipal principal, UUID doctorId,
                                    LocalDate from, LocalDate to) {
        Clinic clinic = requireClinic(principal);
        UUID scopedDoctor = doctorId;
        if (principal.role() == ClinicRole.DOCTOR) {
            if (doctorId != null) {
                principal.assertCanManageDoctor(doctorId);
            }
            scopedDoctor = principal.doctorId();
        } else if (doctorId != null) {
            requireDoctor(principal, doctorId);
        }
        LocalDate today = clinicToday(clinic);
        LocalDate start = from == null ? today : from;
        LocalDate end = to == null ? start.plusDays(generation.horizonDays()) : to;
        if (end.isBefore(start)) {
            throw PortalException.badRequest("to " + end + " is before from " + start + ".");
        }
        if (Duration.between(start.atStartOfDay(), end.atStartOfDay()).toDays()
                > MAX_SLOT_RANGE_DAYS) {
            throw PortalException.badRequest(
                    "Slot range must be at most " + MAX_SLOT_RANGE_DAYS + " days.");
        }
        return portal.listSlots(clinic.id(), scopedDoctor, start, end).stream()
                .map(SlotView::from)
                .toList();
    }

    /**
     * Staff edit of one generated window (see {@link SlotPatch}):
     * capacity override (shrink below the booked count is 409), close
     * (live bookings need acknowledgement, then stand but take no new
     * bookings), reopen, or hand back to the template. Capacity/close
     * become a manual override generation will not undo.
     */
    @Transactional
    public SlotChangeView patchSlot(ClinicPrincipal principal, UUID slotId, SlotPatch patch) {
        Clinic clinic = requireClinic(principal);
        PortalSlot slot = portal.findSlot(clinic.id(), slotId)
                .orElseThrow(() -> PortalException.notFound("Slot not found in this clinic."));
        principal.assertCanManageDoctor(slot.doctorId());
        boolean reset = Boolean.TRUE.equals(patch.resetToTemplate());
        if (!reset && patch.capacity() == null && patch.closed() == null) {
            throw PortalException.badRequest(
                    "Nothing to update: send capacity, closed, or resetToTemplate.");
        }
        if (reset && (patch.capacity() != null || patch.closed() != null)) {
            throw PortalException.badRequest(
                    "resetToTemplate cannot be combined with capacity/closed.");
        }
        LocalDate today = clinicToday(clinic);
        if (slot.date().isBefore(today)) {
            throw PortalException.conflict("Slot " + slot.windowCode() + " on " + slot.date()
                    + " is in the past and can no longer be changed.");
        }
        List<LiveBooking> bookings = portal.liveBookingsInWindow(clinic.id(), slotId);
        List<AffectedBookingView> affected = bookings.stream()
                .map(AffectedBookingView::from).toList();
        List<String> warnings = new ArrayList<>();

        if (reset) {
            boolean unavailable = unavailability
                    .findOpenForDoctorOnDate(clinic.id(), slot.doctorId(), slot.date())
                    .stream()
                    .anyMatch(record -> record.overlaps(slot.start(), slot.end()));
            if (!slot.available() && bookings.isEmpty() && !unavailable) {
                // Staff-closed unbooked window: reopen + clear override so
                // reconcile restores the template shape (generation alone
                // never unblocks a BLOCKED window).
                portal.reopenSlotToTemplate(clinic.id(), slotId);
            } else {
                portal.clearSlotManualOverride(clinic.id(), slotId);
                if (unavailable) {
                    warnings.add("An open unavailability covers this window, so it "
                            + "stays blocked; only the manual override was cleared.");
                }
            }
            generation.generateDoctor(clinic, slot.doctorId());
            warnings.add("Manual override cleared: the window was reconciled with the "
                    + "doctor's schedule template (booked windows are never modified).");
            return new SlotChangeView(SlotView.from(refetchSlot(clinic, slotId)),
                    warnings, affected);
        }

        if (patch.capacity() != null) {
            int capacity = patch.capacity();
            if (capacity < 1) {
                throw PortalException.badRequest("capacity must be at least 1.");
            }
            int bookedFloor = Math.max(slot.bookedCount(), bookings.size());
            if (capacity < bookedFloor) {
                throw PortalException.conflict("Capacity " + capacity
                        + " is below the booked count " + bookedFloor + " for slot "
                        + slot.windowCode() + " on " + slot.date()
                        + "; cancel or move bookings first.");
            }
            if (!portal.updateSlotCapacity(clinic.id(), slotId, capacity)) {
                PortalSlot now = refetchSlot(clinic, slotId);
                throw PortalException.conflict("Capacity " + capacity
                        + " is below the booked count " + now.bookedCount() + " for slot "
                        + slot.windowCode() + " on " + slot.date() + ".");
            }
            if (capacity == bookedFloor && bookedFloor > 0) {
                warnings.add("Capacity now equals the booked count: the window is full "
                        + "and takes no new bookings.");
            } else if (!bookings.isEmpty()) {
                warnings.add(bookings.size() + " live booking(s) already in this window "
                        + "are unaffected by the capacity change.");
            }
            warnings.add("Capacity is now a manual override: template generation will "
                    + "not change this window until resetToTemplate is sent.");
        }

        if (patch.closed() != null) {
            boolean closed = patch.closed();
            PortalSlot current = refetchSlot(clinic, slotId);
            if (closed && !current.available()) {
                warnings.add("Window is already closed (" + current.status() + ").");
            } else if (!closed && current.available()) {
                warnings.add("Window is already open.");
            } else if (closed) {
                if (!bookings.isEmpty() && !Boolean.TRUE.equals(patch.acknowledgeBookings())) {
                    throw PortalException.conflict("Slot " + slot.windowCode() + " on "
                            + slot.date() + " has " + bookings.size()
                            + " live booking(s); resend with acknowledgeBookings=true to "
                            + "close it anyway (existing bookings stand, no new bookings "
                            + "are taken).");
                }
                portal.setSlotClosed(clinic.id(), slotId, true);
                if (!bookings.isEmpty()) {
                    warnings.add("Window closed with " + bookings.size()
                            + " live booking(s): those patients still hold their seats — "
                            + "reschedule or cancel them from the appointments API.");
                } else {
                    warnings.add("Window closed: it takes no new bookings and template "
                            + "generation will not reopen it until resetToTemplate "
                            + "or closed=false is sent.");
                }
            } else {
                PortalDoctor doctor = requireDoctor(principal, slot.doctorId());
                if (!doctor.active()) {
                    throw PortalException.conflict("Doctor is inactive: reactivate the "
                            + "doctor before reopening windows.");
                }
                boolean unavailable = unavailability
                        .findOpenForDoctorOnDate(clinic.id(), slot.doctorId(), slot.date())
                        .stream()
                        .anyMatch(record -> record.overlaps(slot.start(), slot.end()));
                if (unavailable) {
                    throw PortalException.conflict("Doctor has an open unavailability "
                            + "covering this window on " + slot.date()
                            + "; close that record before reopening the window.");
                }
                portal.setSlotClosed(clinic.id(), slotId, false);
                warnings.add("Window reopened as a manual override: template generation "
                        + "will not change it until resetToTemplate is sent.");
            }
        }
        return new SlotChangeView(SlotView.from(refetchSlot(clinic, slotId)),
                warnings, affected);
    }

    private PortalSlot refetchSlot(Clinic clinic, UUID slotId) {
        return portal.findSlot(clinic.id(), slotId)
                .orElseThrow(() -> PortalException.notFound("Slot not found in this clinic."));
    }

    /**
     * Triggers generation/reconciliation now (idempotent, same code as
     * the scheduled sweep). No {@code doctorId} means the whole clinic
     * (a DOCTOR user generates only their own); {@code horizonDays}
     * defaults to the configured horizon.
     */
    public GenerationView generate(ClinicPrincipal principal, UUID doctorId,
                                   Integer horizonDays) {
        Clinic clinic = requireClinic(principal);
        int horizon = horizonDays == null ? generation.horizonDays() : horizonDays;
        if (horizon < 1 || horizon > 90) {
            throw PortalException.badRequest("horizonDays must be between 1 and 90.");
        }
        if (principal.role() == ClinicRole.DOCTOR) {
            if (doctorId != null) {
                principal.assertCanManageDoctor(doctorId);
            }
            requireDoctor(principal, principal.doctorId());
            return GenerationView.from(clinic.id(), principal.doctorId(), horizon,
                    generation.generateDoctor(clinic, principal.doctorId(), horizon));
        }
        if (doctorId != null) {
            requireDoctor(principal, doctorId);
            return GenerationView.from(clinic.id(), doctorId, horizon,
                    generation.generateDoctor(clinic, doctorId, horizon));
        }
        return GenerationView.from(clinic.id(), null, horizon,
                generation.generateClinic(clinic, horizon));
    }

    // ---------- proposal resolution + impact preview ----------

    private record ProposedSchedule(int consultMins, List<TemplateSpec> specs) {
    }

    /**
     * Resolves a submitted schedule into validated template specs:
     * consult length, derived window codes, derived capacities,
     * effective-date defaults, and the #32 overlap rules (checked here
     * for a 400 with portal wording, and again in
     * {@link DoctorScheduleService#replaceDoctorTemplates} on save).
     */
    private ProposedSchedule propose(Clinic clinic, PortalDoctor doctor,
                                     ScheduleCommand command) {
        if (command == null || command.templates() == null) {
            throw PortalException.badRequest(
                    "templates is required (send an empty list to clear the schedule).");
        }
        int consultMins = resolveConsultMins(doctor, command.consultMins());
        List<TemplateSpec> specs = new ArrayList<>();
        for (TemplateCommand template : command.templates()) {
            specs.add(resolveSpec(clinic, consultMins, template,
                    command.effectiveFrom(), command.effectiveTo()));
        }
        validateNoOverlap(specs);
        return new ProposedSchedule(consultMins, List.copyOf(specs));
    }

    private TemplateSpec resolveSpec(Clinic clinic, int consultMins, TemplateCommand command,
                                     LocalDate scheduleEffectiveFrom,
                                     LocalDate scheduleEffectiveTo) {
        if (command.dayOfWeek() == null || command.startTime() == null
                || command.endTime() == null) {
            throw PortalException.badRequest(
                    "Each template window needs dayOfWeek, startTime and endTime.");
        }
        if (!command.startTime().isBefore(command.endTime())) {
            throw PortalException.badRequest("Template window " + command.dayOfWeek() + " "
                    + HH_MM.format(command.startTime()) + "-" + HH_MM.format(command.endTime())
                    + " must start before it ends.");
        }
        String code = command.windowCode() == null || command.windowCode().isBlank()
                ? derivedWindowCode(command.dayOfWeek(), command.startTime(), command.endTime())
                : command.windowCode().trim();
        if (code.length() > 30) {
            throw PortalException.badRequest("windowCode must be 1-30 characters.");
        }
        int capacity;
        if (command.capacity() != null) {
            if (command.capacity() < 1) {
                throw PortalException.badRequest(
                        "capacity for window " + code + " must be at least 1.");
            }
            capacity = command.capacity();
        } else {
            capacity = deriveCapacity(command.startTime(), command.endTime(), consultMins);
            if (capacity < 1) {
                throw PortalException.badRequest("Window " + code + " ("
                        + HH_MM.format(command.startTime()) + "-"
                        + HH_MM.format(command.endTime()) + ") is shorter than consultMins="
                        + consultMins + ", so its derived capacity would be 0; shorten "
                        + "consultMins, lengthen the window, or set capacity explicitly.");
            }
        }
        LocalDate effectiveFrom = command.effectiveFrom() != null ? command.effectiveFrom()
                : scheduleEffectiveFrom != null ? scheduleEffectiveFrom
                : clinicToday(clinic);
        LocalDate effectiveTo = command.effectiveTo() != null ? command.effectiveTo()
                : scheduleEffectiveTo;
        if (effectiveTo != null && effectiveTo.isBefore(effectiveFrom)) {
            throw PortalException.badRequest("effectiveTo " + effectiveTo
                    + " is before effectiveFrom " + effectiveFrom + " for window " + code + ".");
        }
        return new TemplateSpec(command.id(), command.dayOfWeek(), code, command.startTime(),
                command.endTime(), capacity, effectiveFrom, effectiveTo,
                command.active() == null || command.active());
    }

    private static void validateNoOverlap(List<TemplateSpec> specs) {
        for (int i = 0; i < specs.size(); i++) {
            TemplateSpec candidate = specs.get(i);
            if (!candidate.active()) {
                continue;
            }
            for (int j = i + 1; j < specs.size(); j++) {
                TemplateSpec other = specs.get(j);
                if (!other.active() || other.dayOfWeek() != candidate.dayOfWeek()
                        || !effectiveRangesOverlap(candidate, other)) {
                    continue;
                }
                if (other.windowCode().equals(candidate.windowCode())) {
                    throw PortalException.badRequest("Duplicate active " + candidate.dayOfWeek()
                            + " window code " + candidate.windowCode()
                            + " with overlapping effective dates.");
                }
                if (candidate.startTime().isBefore(other.endTime())
                        && other.startTime().isBefore(candidate.endTime())) {
                    throw PortalException.badRequest("Schedule window " + candidate.windowCode()
                            + " (" + HH_MM.format(candidate.startTime()) + "-"
                            + HH_MM.format(candidate.endTime()) + ") overlaps "
                            + candidate.dayOfWeek() + " window " + other.windowCode() + " ("
                            + HH_MM.format(other.startTime()) + "-"
                            + HH_MM.format(other.endTime())
                            + "); split shifts must not overlap.");
                }
            }
        }
    }

    private static boolean effectiveRangesOverlap(TemplateSpec a, TemplateSpec b) {
        LocalDate aTo = a.effectiveTo() == null ? LocalDate.MAX : a.effectiveTo();
        LocalDate bTo = b.effectiveTo() == null ? LocalDate.MAX : b.effectiveTo();
        return !a.effectiveFrom().isAfter(bTo) && !b.effectiveFrom().isAfter(aTo);
    }

    private ImpactView computeImpact(Clinic clinic, PortalDoctor doctor,
                                     ProposedSchedule proposed) {
        LocalDate today = clinicToday(clinic);
        LocalDate horizonEnd = today.plusDays(generation.horizonDays());
        List<PortalSlot> existing = portal.listSlots(clinic.id(), doctor.id(), today, horizonEnd);
        Map<LocalDate, Map<String, PortalSlot>> existingByDateCode = new LinkedHashMap<>();
        for (PortalSlot slot : existing) {
            existingByDateCode.computeIfAbsent(slot.date(), d -> new LinkedHashMap<>())
                    .put(slot.windowCode(), slot);
        }
        Map<UUID, List<LiveBooking>> bookingsByWindow = new LinkedHashMap<>();
        for (LiveBooking booking : portal.liveBookings(clinic.id(), doctor.id(), today,
                horizonEnd)) {
            bookingsByWindow.computeIfAbsent(booking.windowId(), id -> new ArrayList<>())
                    .add(booking);
        }
        Set<LocalDate> holidays = schedules.holidayDates(clinic.id(), today, horizonEnd);

        int created = 0;
        int updated = 0;
        int cancelled = 0;
        int keptBooked = 0;
        int keptManual = 0;
        int skippedHoliday = 0;
        int skippedUnavailable = 0;
        int unchanged = 0;
        List<AffectedWindowView> affectedWindows = new ArrayList<>();
        Map<UUID, LiveBooking> affectedBookings = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();

        for (LocalDate date = today; !date.isAfter(horizonEnd); date = date.plusDays(1)) {
            Map<String, PortalSlot> dayExisting =
                    existingByDateCode.getOrDefault(date, Map.of());
            List<TemplateSpec> desired = new ArrayList<>();
            // An inactive doctor generates nothing: generation cancels
            // their generated unbooked windows, booked ones stand.
            for (TemplateSpec spec : doctor.active() ? proposed.specs()
                    : List.<TemplateSpec>of()) {
                if (spec.active() && spec.dayOfWeek() == date.getDayOfWeek()
                        && !date.isBefore(spec.effectiveFrom())
                        && (spec.effectiveTo() == null || !date.isAfter(spec.effectiveTo()))) {
                    desired.add(spec);
                }
            }
            Set<String> desiredCodes = new java.util.HashSet<>();
            for (TemplateSpec spec : desired) {
                desiredCodes.add(spec.windowCode());
                PortalSlot current = dayExisting.get(spec.windowCode());
                boolean holiday = holidays.contains(date);
                LocalDate day = date;
                boolean unavailable = !holiday && unavailability
                        .findOpenForDoctorOnDate(clinic.id(), doctor.id(), day).stream()
                        .anyMatch(record -> record.overlaps(spec.startTime(), spec.endTime()));
                if (holiday || unavailable) {
                    if (holiday) {
                        skippedHoliday++;
                    } else {
                        skippedUnavailable++;
                    }
                    if (current != null && current.scheduleTemplateId() != null
                            && !current.manualOverride() && !current.isBooked()
                            && current.available()) {
                        cancelled++;
                        affectedWindows.add(affected(current, "CANCELLED", spec,
                                (holiday ? "Clinic holiday" : "Doctor unavailable")
                                        + ": generated window would be cancelled."));
                    } else if (current != null && current.isBooked()) {
                        keptBooked++;
                        affectedWindows.add(affected(current, "KEPT_BOOKED", spec,
                                (holiday ? "Clinic holiday" : "Doctor unavailable")
                                        + " but the window has bookings, so it stands."));
                        collectBookings(bookingsByWindow, current, affectedBookings);
                    }
                    continue;
                }
                if (current == null) {
                    if (doctor.active()) {
                        created++;
                        affectedWindows.add(new AffectedWindowView(null, date, spec.windowCode(),
                                spec.startTime(), spec.endTime(), spec.capacity(), 0, "CREATED",
                                spec.startTime(), spec.endTime(), spec.capacity(),
                                "New bookable window would be generated."));
                    }
                    continue;
                }
                boolean differs = !current.start().equals(spec.startTime())
                        || !current.end().equals(spec.endTime())
                        || current.capacity() != spec.capacity()
                        || !current.available();
                if (current.manualOverride()) {
                    if (differs) {
                        keptManual++;
                        affectedWindows.add(affected(current, "KEPT_MANUAL_OVERRIDE", spec,
                                "Staff manually overrode this window; it stands until "
                                        + "resetToTemplate."));
                    } else {
                        unchanged++;
                    }
                } else if (current.isBooked()) {
                    if (differs) {
                        keptBooked++;
                        affectedWindows.add(affected(current, "KEPT_BOOKED", spec,
                                "Window has bookings, so its current times/capacity stand; "
                                        + "the new template applies to unbooked windows."));
                        collectBookings(bookingsByWindow, current, affectedBookings);
                    } else {
                        unchanged++;
                    }
                } else if ("BLOCKED".equals(current.status())
                        || "UNAVAILABLE".equals(current.status())) {
                    keptManual++;
                    affectedWindows.add(affected(current, "KEPT_BLOCKED", spec,
                            "Window is blocked and generation leaves blocked windows alone."));
                } else if (differs) {
                    updated++;
                    affectedWindows.add(affected(current, "UPDATED", spec,
                            "Unbooked window would be brought in line with the new template."));
                } else {
                    unchanged++;
                }
            }
            for (PortalSlot current : dayExisting.values()) {
                if (desiredCodes.contains(current.windowCode())
                        || current.scheduleTemplateId() == null) {
                    continue;
                }
                if (current.manualOverride()) {
                    keptManual++;
                    affectedWindows.add(affected(current, "KEPT_MANUAL_OVERRIDE", null,
                            "No longer in the schedule, but staff manually overrode this "
                                    + "window; it stands until resetToTemplate."));
                } else if (current.isBooked()) {
                    keptBooked++;
                    affectedWindows.add(affected(current, "KEPT_BOOKED", null,
                            "No longer in the schedule, but the window has bookings, "
                                    + "so it stands; move those patients if needed."));
                    collectBookings(bookingsByWindow, current, affectedBookings);
                } else if (current.available()) {
                    cancelled++;
                    affectedWindows.add(affected(current, "CANCELLED", null,
                            "No longer in the schedule: generated unbooked window "
                                    + "would be cancelled."));
                } else {
                    unchanged++;
                }
            }
        }

        affectedWindows.sort(Comparator.comparing(AffectedWindowView::date)
                .thenComparing(AffectedWindowView::start)
                .thenComparing(AffectedWindowView::windowCode));
        if (keptBooked > 0) {
            warnings.add(keptBooked + " booked window(s) in the horizon keep their current "
                    + "times/capacity; " + affectedBookings.size()
                    + " live booking(s) are listed in affectedBookings.");
        }
        if (keptManual > 0) {
            warnings.add(keptManual + " manually overridden/blocked window(s) stand as staff "
                    + "set them; reset them to the template from the slots API if needed.");
        }
        if (!doctor.active()) {
            warnings.add("Doctor is inactive: no new windows would be generated until "
                    + "the doctor is reactivated.");
        }
        return new ImpactView(today, horizonEnd, created, updated, cancelled, keptBooked,
                keptManual, skippedHoliday, skippedUnavailable, unchanged,
                List.copyOf(affectedWindows),
                affectedBookings.values().stream().map(AffectedBookingView::from).toList(),
                warnings);
    }

    private static AffectedWindowView affected(PortalSlot current, String change,
                                               TemplateSpec proposed, String detail) {
        return new AffectedWindowView(current.id(), current.date(), current.windowCode(),
                current.start(), current.end(), current.capacity(), current.bookedCount(),
                change,
                proposed == null ? null : proposed.startTime(),
                proposed == null ? null : proposed.endTime(),
                proposed == null ? null : proposed.capacity(),
                detail);
    }

    private static void collectBookings(Map<UUID, List<LiveBooking>> bookingsByWindow,
                                        PortalSlot window,
                                        Map<UUID, LiveBooking> affectedBookings) {
        for (LiveBooking booking : bookingsByWindow.getOrDefault(window.id(), List.of())) {
            affectedBookings.put(booking.appointmentId(), booking);
        }
    }

    // ---------- shared helpers ----------

    /** {@code floor(windowMinutes / consultMins)} — the one capacity derivation. */
    static int deriveCapacity(LocalTime start, LocalTime end, int consultMins) {
        long minutes = Duration.between(start, end).toMinutes();
        return consultMins <= 0 ? 0 : (int) (minutes / consultMins);
    }

    private static String derivedWindowCode(DayOfWeek day, LocalTime start, LocalTime end) {
        return day.name().substring(0, 3) + "_"
                + start.format(DateTimeFormatter.ofPattern("HHmm")) + "_"
                + end.format(DateTimeFormatter.ofPattern("HHmm"));
    }

    private int resolveConsultMins(PortalDoctor doctor, Integer requested) {
        return requested == null ? doctor.consultMins()
                : requireConsultMins(requested, "consultMins");
    }

    private static int requireConsultMins(int value, String field) {
        if (value < 1 || value > MAX_CONSULT_MINS) {
            throw PortalException.badRequest(
                    field + " must be between 1 and " + MAX_CONSULT_MINS + " minutes.");
        }
        return value;
    }

    private static String requireName(String name, String label) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 150) {
            throw PortalException.badRequest(label + " must be 1-150 characters.");
        }
        return trimmed;
    }

    private static String trimmedOrNull(String value, int maxLength, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw PortalException.badRequest(
                    field + " must be at most " + maxLength + " characters.");
        }
        return trimmed;
    }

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

    private LocalDate clinicToday(Clinic clinic) {
        return LocalDate.now(clock.withZone(clinic.zone()));
    }
}
