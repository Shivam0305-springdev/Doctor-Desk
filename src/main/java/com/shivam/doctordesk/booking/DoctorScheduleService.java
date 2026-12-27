package com.shivam.doctordesk.booking;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.booking.DailySlotGenerationService.WindowSpec;
import com.shivam.doctordesk.booking.ScheduleGenerationService.GenerationSummary;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ClinicHoliday;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ScheduleTemplate;

/**
 * Staff-facing management of doctor schedule templates and clinic holidays
 * (issue #32), behind the admin API. Every mutation validates, persists, and
 * then immediately reconciles the affected doctor's/clinic's generated
 * windows in the same transaction, so a template or holiday change is
 * reflected in bookable windows at once — for future unbooked windows only;
 * booked windows are never modified (see
 * {@link DailySlotGenerationService#reconcileForDay}).
 *
 * <p>Validation:
 * <ul>
 *   <li>The doctor must be an active doctor of the clinic.</li>
 *   <li>Window code 1-30 chars, start before end, capacity &gt; 0 (the
 *       {@link WindowSpec} rules), effective range not reversed.</li>
 *   <li>An active template must not clash with another active template of
 *       the same doctor and day whose effective range overlaps: neither the
 *       same window code (one identity per day) nor overlapping times
 *       (split shifts must be disjoint; adjacent windows are fine).
 *       Effective-dating the old template to end before the new one starts
 *       is the supported way to change capacity/timing from a future date.
 *       Inactive templates may overlap anything; activating one re-checks.</li>
 *   <li>One holiday per clinic per date.</li>
 * </ul>
 */
@Service
public class DoctorScheduleService {

    /** A template mutation plus the generation it triggered. */
    public record TemplateChange(ScheduleTemplate template, GenerationSummary generation) {
    }

    /** A holiday mutation plus the generation it triggered. */
    public record HolidayChange(ClinicHoliday holiday, GenerationSummary generation) {
    }

    private final ClinicRepository clinics;
    private final DoctorScheduleRepository schedules;
    private final ScheduleGenerationService generation;

    public DoctorScheduleService(ClinicRepository clinics, DoctorScheduleRepository schedules,
                                 ScheduleGenerationService generation) {
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.schedules = Objects.requireNonNull(schedules, "schedules");
        this.generation = Objects.requireNonNull(generation, "generation");
    }

    // ---------- templates ----------

    @Transactional
    public TemplateChange createTemplate(Clinic clinic, UUID doctorId, DayOfWeek dayOfWeek,
                                         String windowCode, LocalTime startTime, LocalTime endTime,
                                         int capacity, LocalDate effectiveFrom,
                                         LocalDate effectiveTo, boolean active) {
        Objects.requireNonNull(clinic, "clinic");
        requireDoctor(clinic, doctorId);
        String code = validatedCode(windowCode, startTime, endTime, capacity);
        validatedEffectiveRange(effectiveFrom, effectiveTo);
        ScheduleTemplate candidate = new ScheduleTemplate(UUID.randomUUID(), clinic.id(), doctorId,
                Objects.requireNonNull(dayOfWeek, "dayOfWeek"), code, startTime, endTime, capacity,
                effectiveFrom, effectiveTo, active, null, null);
        validateNoClash(candidate, null);
        ScheduleTemplate saved = schedules.insertTemplate(clinic.id(), doctorId, dayOfWeek, code,
                startTime, endTime, capacity, effectiveFrom, effectiveTo, active);
        return new TemplateChange(saved, generation.generateDoctor(clinic, doctorId));
    }

    /**
     * Full replacement of a template's editable fields. Clinic and doctor
     * never move: to move a schedule to another doctor, deactivate here and
     * create there, so generated-window provenance stays unambiguous.
     */
    @Transactional
    public TemplateChange updateTemplate(Clinic clinic, UUID templateId, DayOfWeek dayOfWeek,
                                         String windowCode, LocalTime startTime, LocalTime endTime,
                                         int capacity, LocalDate effectiveFrom,
                                         LocalDate effectiveTo, boolean active) {
        Objects.requireNonNull(clinic, "clinic");
        ScheduleTemplate existing = getTemplate(clinic, templateId);
        String code = validatedCode(windowCode, startTime, endTime, capacity);
        validatedEffectiveRange(effectiveFrom, effectiveTo);
        ScheduleTemplate candidate = new ScheduleTemplate(existing.id(), clinic.id(),
                existing.doctorId(), Objects.requireNonNull(dayOfWeek, "dayOfWeek"), code,
                startTime, endTime, capacity, effectiveFrom, effectiveTo, active,
                existing.createdAt(), existing.updatedAt());
        validateNoClash(candidate, existing.id());
        if (!schedules.updateTemplate(candidate)) {
            throw new ScheduleTemplateNotFoundException(
                    "schedule template " + templateId + " not found in clinic " + clinic.id());
        }
        ScheduleTemplate saved = getTemplate(clinic, templateId);
        return new TemplateChange(saved, generation.generateDoctor(clinic, existing.doctorId()));
    }

    /**
     * Deactivates a template (the delete operation): generated unbooked
     * windows are cancelled by the reconcile, booked ones stay, and the row
     * remains so window provenance and history survive. Idempotent.
     */
    @Transactional
    public TemplateChange deactivateTemplate(Clinic clinic, UUID templateId) {
        Objects.requireNonNull(clinic, "clinic");
        ScheduleTemplate existing = getTemplate(clinic, templateId);
        if (existing.active()) {
            ScheduleTemplate inactive = new ScheduleTemplate(existing.id(), existing.clinicId(),
                    existing.doctorId(), existing.dayOfWeek(), existing.windowCode(),
                    existing.startTime(), existing.endTime(), existing.capacity(),
                    existing.effectiveFrom(), existing.effectiveTo(), false,
                    existing.createdAt(), existing.updatedAt());
            schedules.updateTemplate(inactive);
        }
        ScheduleTemplate saved = getTemplate(clinic, templateId);
        return new TemplateChange(saved, generation.generateDoctor(clinic, existing.doctorId()));
    }

    public ScheduleTemplate getTemplate(Clinic clinic, UUID templateId) {
        Objects.requireNonNull(clinic, "clinic");
        Objects.requireNonNull(templateId, "templateId");
        return schedules.findTemplate(clinic.id(), templateId)
                .orElseThrow(() -> new ScheduleTemplateNotFoundException(
                        "schedule template " + templateId + " not found in clinic " + clinic.id()));
    }

    public List<ScheduleTemplate> listTemplates(Clinic clinic, UUID doctorId, boolean activeOnly) {
        Objects.requireNonNull(clinic, "clinic");
        if (doctorId != null) {
            requireDoctor(clinic, doctorId);
        }
        return schedules.listTemplates(clinic.id(), doctorId, activeOnly);
    }

    // ---------- holidays ----------

    @Transactional
    public HolidayChange createHoliday(Clinic clinic, LocalDate holidayDate, String name) {
        Objects.requireNonNull(clinic, "clinic");
        Objects.requireNonNull(holidayDate, "holidayDate");
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 150) {
            throw new IllegalArgumentException("holiday name must be 1-150 characters");
        }
        schedules.findHolidayOn(clinic.id(), holidayDate).ifPresent(existing -> {
            throw new IllegalArgumentException("clinic " + clinic.id() + " already has a holiday on "
                    + holidayDate + " (" + existing.name() + ")");
        });
        ClinicHoliday saved = schedules.insertHoliday(clinic.id(), holidayDate, trimmed);
        return new HolidayChange(saved, generation.generateClinic(clinic));
    }

    /**
     * Removes a holiday and regenerates: windows the holiday cancelled are
     * reactivated from their templates, booked windows were never touched.
     */
    @Transactional
    public HolidayChange deleteHoliday(Clinic clinic, UUID holidayId) {
        Objects.requireNonNull(clinic, "clinic");
        Objects.requireNonNull(holidayId, "holidayId");
        ClinicHoliday existing = schedules.findHoliday(clinic.id(), holidayId)
                .orElseThrow(() -> new ClinicHolidayNotFoundException(
                        "clinic holiday " + holidayId + " not found in clinic " + clinic.id()));
        schedules.deleteHoliday(clinic.id(), holidayId);
        return new HolidayChange(existing, generation.generateClinic(clinic));
    }

    public List<ClinicHoliday> listHolidays(Clinic clinic, LocalDate from, LocalDate to) {
        Objects.requireNonNull(clinic, "clinic");
        if (from != null && to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("holiday range end " + to + " is before start " + from);
        }
        return schedules.listHolidays(clinic.id(), from, to);
    }

    // ---------- validation ----------

    private void requireDoctor(Clinic clinic, UUID doctorId) {
        Objects.requireNonNull(doctorId, "doctorId");
        if (clinics.findDoctor(clinic.id(), doctorId).isEmpty()) {
            throw new DoctorNotInClinicException(
                    "doctor " + doctorId + " is not an active doctor of clinic " + clinic.id());
        }
    }

    /** Reuses the WindowSpec rules; returns the trimmed window code. */
    private static String validatedCode(String windowCode, LocalTime startTime, LocalTime endTime,
                                        int capacity) {
        Objects.requireNonNull(windowCode, "windowCode");
        return new WindowSpec(windowCode, startTime, endTime, capacity).code();
    }

    private static void validatedEffectiveRange(LocalDate effectiveFrom, LocalDate effectiveTo) {
        Objects.requireNonNull(effectiveFrom, "effectiveFrom");
        if (effectiveTo != null && effectiveTo.isBefore(effectiveFrom)) {
            throw new IllegalArgumentException("effectiveTo " + effectiveTo
                    + " is before effectiveFrom " + effectiveFrom);
        }
    }

    private void validateNoClash(ScheduleTemplate candidate, UUID excludeTemplateId) {
        if (!candidate.active()) {
            return;
        }
        for (ScheduleTemplate other : schedules.findActiveTemplates(
                candidate.clinicId(), candidate.doctorId())) {
            if (other.id().equals(excludeTemplateId)
                    || other.dayOfWeek() != candidate.dayOfWeek()
                    || !candidate.effectiveRangeOverlaps(other)) {
                continue;
            }
            if (other.windowCode().equals(candidate.windowCode())) {
                throw new IllegalArgumentException("doctor " + candidate.doctorId() + " already has an "
                        + "active " + candidate.dayOfWeek() + " template with window code "
                        + candidate.windowCode() + " effective " + other.effectiveFrom() + " to "
                        + (other.effectiveTo() == null ? "open-ended" : other.effectiveTo())
                        + "; effective-date it to end first or edit it instead");
            }
            if (candidate.timeOverlaps(other)) {
                throw new IllegalArgumentException("schedule window " + candidate.windowCode() + " ("
                        + candidate.startTime() + "-" + candidate.endTime() + ") overlaps active "
                        + candidate.dayOfWeek() + " template " + other.windowCode() + " ("
                        + other.startTime() + "-" + other.endTime() + ") for doctor "
                        + candidate.doctorId());
            }
        }
    }
}
