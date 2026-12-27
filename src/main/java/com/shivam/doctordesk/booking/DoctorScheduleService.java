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
 *   <li>The doctor must belong to the clinic (an inactive doctor's
 *       schedule can be prepared; generation creates no windows for them
 *       until reactivation).</li>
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

    /**
     * One window of a whole-week schedule replacement (portal
     * {@code PUT /api/doctors/{id}/schedule}, issue #35). {@code id} may
     * name the existing template to update; when null the template is
     * matched by {@code (dayOfWeek, windowCode)} or created.
     */
    public record TemplateSpec(UUID id, DayOfWeek dayOfWeek, String windowCode,
                               LocalTime startTime, LocalTime endTime, int capacity,
                               LocalDate effectiveFrom, LocalDate effectiveTo, boolean active) {
    }

    /** A whole-week replacement: saved templates, how many were retired, generation. */
    public record ScheduleReplacement(List<ScheduleTemplate> templates, int deactivatedTemplates,
                                      GenerationSummary generation) {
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

    /**
     * Replaces a doctor's whole weekly schedule in one transaction
     * (issue #35): the proposed set is validated as a set first (split
     * shifts must be disjoint, one window code per day per overlapping
     * effective range — the same rules as single-template create/edit),
     * existing templates matched by id or {@code (day, windowCode)} are
     * updated in place so their identity and generated-window provenance
     * survive, unmatched existing templates are deactivated (soft
     * delete), new ones are created, and generation reconciles the
     * doctor's future windows once at the end. Booked windows are never
     * modified by that reconcile. An empty {@code specs} list clears the
     * schedule.
     */
    @Transactional
    public ScheduleReplacement replaceDoctorTemplates(Clinic clinic, UUID doctorId,
                                                      List<TemplateSpec> specs) {
        Objects.requireNonNull(clinic, "clinic");
        Objects.requireNonNull(specs, "specs");
        requireDoctor(clinic, doctorId);

        List<ScheduleTemplate> existing = schedules.listTemplates(clinic.id(), doctorId, false);
        java.util.Map<UUID, ScheduleTemplate> existingById = new java.util.HashMap<>();
        for (ScheduleTemplate template : existing) {
            existingById.put(template.id(), template);
        }

        // Resolve and validate the proposed set before touching anything.
        List<ScheduleTemplate> proposed = new java.util.ArrayList<>();
        java.util.Set<UUID> matchedIds = new java.util.HashSet<>();
        for (TemplateSpec spec : specs) {
            Objects.requireNonNull(spec, "template spec");
            String code = validatedCode(spec.windowCode(), spec.startTime(), spec.endTime(),
                    spec.capacity());
            validatedEffectiveRange(spec.effectiveFrom(), spec.effectiveTo());
            ScheduleTemplate match = null;
            if (spec.id() != null) {
                match = existingById.get(spec.id());
                if (match == null) {
                    throw new ScheduleTemplateNotFoundException("schedule template " + spec.id()
                            + " not found for doctor " + doctorId + " in clinic " + clinic.id());
                }
            } else {
                for (ScheduleTemplate candidate : existing) {
                    if (!matchedIds.contains(candidate.id())
                            && candidate.dayOfWeek() == spec.dayOfWeek()
                            && candidate.windowCode().equals(code)) {
                        match = candidate;
                        break;
                    }
                }
            }
            if (match != null && !matchedIds.add(match.id())) {
                throw new IllegalArgumentException(
                        "schedule template " + match.id() + " is listed more than once");
            }
            proposed.add(new ScheduleTemplate(
                    match == null ? UUID.randomUUID() : match.id(), clinic.id(), doctorId,
                    Objects.requireNonNull(spec.dayOfWeek(), "dayOfWeek"), code,
                    spec.startTime(), spec.endTime(), spec.capacity(),
                    spec.effectiveFrom(), spec.effectiveTo(), spec.active(),
                    match == null ? null : match.createdAt(),
                    match == null ? null : match.updatedAt()));
        }
        validateProposedSet(proposed);

        int deactivated = 0;
        for (ScheduleTemplate template : existing) {
            if (template.active() && !matchedIds.contains(template.id())) {
                schedules.updateTemplate(new ScheduleTemplate(template.id(), template.clinicId(),
                        template.doctorId(), template.dayOfWeek(), template.windowCode(),
                        template.startTime(), template.endTime(), template.capacity(),
                        template.effectiveFrom(), template.effectiveTo(), false,
                        template.createdAt(), template.updatedAt()));
                deactivated++;
            }
        }
        List<ScheduleTemplate> saved = new java.util.ArrayList<>();
        for (ScheduleTemplate template : proposed) {
            if (existingById.containsKey(template.id())) {
                schedules.updateTemplate(template);
                saved.add(getTemplate(clinic, template.id()));
            } else {
                saved.add(schedules.insertTemplate(clinic.id(), doctorId, template.dayOfWeek(),
                        template.windowCode(), template.startTime(), template.endTime(),
                        template.capacity(), template.effectiveFrom(), template.effectiveTo(),
                        template.active()));
            }
        }
        return new ScheduleReplacement(List.copyOf(saved), deactivated,
                generation.generateDoctor(clinic, doctorId));
    }

    /** Pairwise clash check over a proposed template set (see class rules). */
    private static void validateProposedSet(List<ScheduleTemplate> proposed) {
        for (int i = 0; i < proposed.size(); i++) {
            ScheduleTemplate candidate = proposed.get(i);
            if (!candidate.active()) {
                continue;
            }
            for (int j = i + 1; j < proposed.size(); j++) {
                ScheduleTemplate other = proposed.get(j);
                if (!other.active() || other.dayOfWeek() != candidate.dayOfWeek()
                        || !candidate.effectiveRangeOverlaps(other)) {
                    continue;
                }
                if (other.windowCode().equals(candidate.windowCode())) {
                    throw new IllegalArgumentException("doctor " + candidate.doctorId()
                            + " already has an active " + candidate.dayOfWeek()
                            + " template with window code " + candidate.windowCode()
                            + " in the submitted schedule");
                }
                if (candidate.timeOverlaps(other)) {
                    throw new IllegalArgumentException("schedule window " + candidate.windowCode()
                            + " (" + candidate.startTime() + "-" + candidate.endTime()
                            + ") overlaps active " + candidate.dayOfWeek() + " template "
                            + other.windowCode() + " (" + other.startTime() + "-"
                            + other.endTime() + ") for doctor " + candidate.doctorId());
                }
            }
        }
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
        // Any state: an inactive doctor's schedule may be prepared before
        // reactivation (issue #35); generation creates no windows for an
        // inactive doctor and cancels their generated unbooked ones.
        if (clinics.findDoctorAnyState(clinic.id(), doctorId).isEmpty()) {
            throw new DoctorNotInClinicException(
                    "doctor " + doctorId + " is not a doctor of clinic " + clinic.id());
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
