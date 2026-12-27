package com.shivam.doctordesk.booking;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.shivam.doctordesk.booking.DailySlotGenerationService.ReconciliationResult;
import com.shivam.doctordesk.booking.DailySlotGenerationService.WindowSpec;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ScheduleTemplate;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository;

/**
 * Automatic slot-window generation from doctor schedule templates (issue
 * #32): for every active clinic, each doctor's active templates are turned
 * into bookable {@code t_slot_windows} rows from the clinic-local today
 * through {@code horizonDays} ahead (default 14), reconciled day by day by
 * {@link DailySlotGenerationService#reconcileForDay}.
 *
 * <p>When it runs:
 * <ul>
 *   <li>An hourly scheduled sweep. Generation is idempotent (insert-if-absent
 *       plus unbooked-only reconciliation), so sweeping hourly is safe and
 *       makes the horizon advance within an hour of each clinic's local
 *       midnight whatever timezone the clinic is in — a single daily cron in
 *       server time could not do that for clinics in other zones.</li>
 *   <li>Once on startup ({@link ApplicationReadyEvent}) as a backfill, so a
 *       deployment that was down over midnight catches up immediately
 *       instead of waiting for the next sweep. A backfill failure is logged,
 *       never fatal to startup; the next sweep retries.</li>
 *   <li>Immediately for the affected doctor/clinic when staff create or edit
 *       a template or holiday through the admin API
 *       ({@code DoctorScheduleService}), and on demand via the admin
 *       manual-run endpoint.</li>
 * </ul>
 *
 * <p>Behaviour guarantees (enforced in {@code DailySlotGenerationService}
 * and {@code SlotWindowRepository}): re-runs create no duplicates and never
 * reset {@code booked_count}; template changes apply to future unbooked
 * windows only; booked windows are never modified or cancelled; clinic
 * holidays and doctor unavailability produce no new windows and cancel
 * previously generated unbooked ones; a doctor who is no longer active has
 * their generated unbooked windows cancelled. Every run logs
 * created/updated/cancelled/skipped counts per clinic and doctor plus the
 * run duration, and failures are logged at error level per clinic/doctor
 * without stopping the rest of the sweep.
 */
@Service
public class ScheduleGenerationService {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleGenerationService.class);

    /** What one generation run did, across every clinic/doctor it touched. */
    public record GenerationSummary(int clinics, int doctors, int created, int updated,
                                    int cancelled, int skippedUnavailable, int skippedHoliday,
                                    int existing, int failures, long durationMillis) {

        static GenerationSummary empty(long durationMillis) {
            return new GenerationSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, durationMillis);
        }
    }

    /** Mutable accumulator folded into a {@link GenerationSummary}. */
    private static final class Totals {
        private int clinics;
        private int doctors;
        private int created;
        private int updated;
        private int cancelled;
        private int skippedUnavailable;
        private int skippedHoliday;
        private int existing;
        private int failures;

        void add(ReconciliationResult result) {
            created += result.createdCount();
            updated += result.updatedCount();
            cancelled += result.cancelledCount();
            skippedUnavailable += result.skippedUnavailableCount();
            skippedHoliday += result.skippedHolidayCount();
            existing += result.existingCount();
        }

        GenerationSummary summary(long startedNanos) {
            long durationMillis = (System.nanoTime() - startedNanos) / 1_000_000;
            return new GenerationSummary(clinics, doctors, created, updated, cancelled,
                    skippedUnavailable, skippedHoliday, existing, failures, durationMillis);
        }
    }

    private final ClinicRepository clinics;
    private final DoctorScheduleRepository schedules;
    private final SlotWindowRepository slotWindows;
    private final DailySlotGenerationService dailyGeneration;
    private final ScheduleGenerationProperties properties;
    private final Clock clock;

    public ScheduleGenerationService(ClinicRepository clinics, DoctorScheduleRepository schedules,
                                     SlotWindowRepository slotWindows,
                                     DailySlotGenerationService dailyGeneration,
                                     ScheduleGenerationProperties properties, Clock clock) {
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.schedules = Objects.requireNonNull(schedules, "schedules");
        this.slotWindows = Objects.requireNonNull(slotWindows, "slotWindows");
        this.dailyGeneration = Objects.requireNonNull(dailyGeneration, "dailyGeneration");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Hourly sweep; the interval is {@code slot-generation.poll-interval-ms}. */
    @Scheduled(fixedDelayString = "${slot-generation.poll-interval-ms:3600000}",
            initialDelayString = "${slot-generation.poll-initial-delay-ms:3600000}")
    public void scheduledSweep() {
        if (!properties.enabled()) {
            return;
        }
        try {
            generateAll("scheduled");
        } catch (RuntimeException e) {
            // Per-clinic failures are already counted inside generateAll; this
            // guard keeps an unexpected failure from killing the schedule.
            LOG.error("Slot generation sweep failed", e);
        }
    }

    /** Startup backfill: generate from today to the horizon if runs were missed. */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillOnStartup() {
        if (!properties.enabled()) {
            LOG.info("Slot generation disabled; skipping startup backfill");
            return;
        }
        try {
            generateAll("startup-backfill");
        } catch (RuntimeException e) {
            LOG.error("Slot generation startup backfill failed; the scheduled sweep will retry", e);
        }
    }

    /**
     * Generates/reconciles every active clinic. One clinic's failure is
     * logged and counted, never stops the others, and the next run retries
     * it (generation is idempotent).
     */
    public GenerationSummary generateAll(String trigger) {
        long started = System.nanoTime();
        Totals totals = new Totals();
        for (Clinic clinic : clinics.findAllActive()) {
            totals.clinics++;
            try {
                addClinic(totals, clinic);
            } catch (RuntimeException e) {
                totals.failures++;
                LOG.error("Slot generation failed clinic={} trigger={}", clinic.id(), trigger, e);
            }
        }
        GenerationSummary summary = totals.summary(started);
        LOG.info("Slot generation trigger={} clinics={} doctors={} created={} updated={} "
                        + "cancelled={} skippedUnavailable={} skippedHoliday={} existing={} "
                        + "failures={} durationMs={}",
                trigger, summary.clinics(), summary.doctors(), summary.created(), summary.updated(),
                summary.cancelled(), summary.skippedUnavailable(), summary.skippedHoliday(),
                summary.existing(), summary.failures(), summary.durationMillis());
        return summary;
    }

    /** Generates/reconciles one clinic (admin manual run, holiday edits). */
    public GenerationSummary generateClinic(Clinic clinic) {
        return generateClinic(clinic, properties.horizonDays());
    }

    /**
     * Generates/reconciles one clinic through an explicit horizon
     * (portal {@code POST /api/slots/generate}, issue #35). Idempotent,
     * exactly like the scheduled sweep.
     */
    public GenerationSummary generateClinic(Clinic clinic, int horizonDays) {
        Objects.requireNonNull(clinic, "clinic");
        requireHorizon(horizonDays);
        long started = System.nanoTime();
        Totals totals = new Totals();
        totals.clinics = 1;
        addClinic(totals, clinic, horizonDays);
        return totals.summary(started);
    }

    /** Generates/reconciles one doctor (template create/edit). */
    public GenerationSummary generateDoctor(Clinic clinic, UUID doctorId) {
        return generateDoctor(clinic, doctorId, properties.horizonDays());
    }

    /** Generates/reconciles one doctor through an explicit horizon (issue #35). */
    public GenerationSummary generateDoctor(Clinic clinic, UUID doctorId, int horizonDays) {
        Objects.requireNonNull(clinic, "clinic");
        Objects.requireNonNull(doctorId, "doctorId");
        requireHorizon(horizonDays);
        long started = System.nanoTime();
        Totals totals = new Totals();
        totals.clinics = 1;
        totals.doctors = 1;
        addDoctor(totals, clinic, doctorId, clinicToday(clinic), horizonDays);
        return totals.summary(started);
    }

    /** The configured generation horizon, for portal defaults/previews. */
    public int horizonDays() {
        return properties.horizonDays();
    }

    private static void requireHorizon(int horizonDays) {
        if (horizonDays < 1 || horizonDays > 90) {
            throw new IllegalArgumentException(
                    "horizonDays must be between 1 and 90, was " + horizonDays);
        }
    }

    private void addClinic(Totals totals, Clinic clinic) {
        addClinic(totals, clinic, properties.horizonDays());
    }

    private void addClinic(Totals totals, Clinic clinic, int horizonDays) {
        LocalDate today = clinicToday(clinic);
        // Every doctor who might need work: active doctors (generate),
        // doctors with active templates or generated windows who are no
        // longer active (cancel their generated unbooked windows).
        Set<UUID> doctorIds = new LinkedHashSet<>();
        for (Doctor doctor : clinics.findActiveDoctors(clinic.id())) {
            doctorIds.add(doctor.id());
        }
        doctorIds.addAll(schedules.doctorIdsWithActiveTemplates(clinic.id()));
        doctorIds.addAll(slotWindows.doctorIdsWithGeneratedWindows(clinic.id(), today));
        for (UUID doctorId : doctorIds) {
            totals.doctors++;
            try {
                addDoctor(totals, clinic, doctorId, today, horizonDays);
            } catch (RuntimeException e) {
                totals.failures++;
                LOG.error("Slot generation failed clinic={} doctor={}", clinic.id(), doctorId, e);
            }
        }
    }

    private void addDoctor(Totals totals, Clinic clinic, UUID doctorId, LocalDate today,
                           int horizonDays) {
        if (clinics.findDoctor(clinic.id(), doctorId).isEmpty()) {
            int cancelled = slotWindows.cancelGeneratedUnbookedFrom(clinic.id(), doctorId, today);
            totals.cancelled += cancelled;
            if (cancelled > 0) {
                LOG.info("Slot generation clinic={} doctor={} inactive, cancelled={} generated windows",
                        clinic.id(), doctorId, cancelled);
            }
            return;
        }

        List<ScheduleTemplate> templates = schedules.findActiveTemplates(clinic.id(), doctorId);
        LocalDate horizonEnd = today.plusDays(horizonDays);
        // Reconcile (but do not create) beyond the horizon too, so template
        // changes reach windows generated under a previously longer horizon.
        LocalDate reconcileEnd = slotWindows.maxGeneratedDate(clinic.id(), doctorId, today)
                .filter(max -> max.isAfter(horizonEnd))
                .orElse(horizonEnd);
        Set<LocalDate> holidays = schedules.holidayDates(clinic.id(), today, reconcileEnd);

        Totals doctorTotals = new Totals();
        for (LocalDate date = today; !date.isAfter(reconcileEnd); date = date.plusDays(1)) {
            List<WindowSpec> desired = new ArrayList<>();
            for (ScheduleTemplate template : templates) {
                if (template.appliesOn(date)) {
                    desired.add(new WindowSpec(template.windowCode(), template.startTime(),
                            template.endTime(), template.capacity(), template.id()));
                }
            }
            ReconciliationResult result = dailyGeneration.reconcileForDay(
                    clinic.id(), doctorId, date, desired,
                    holidays.contains(date), !date.isAfter(horizonEnd));
            doctorTotals.add(result);
            totals.add(result);
        }
        LOG.info("Slot generation clinic={} doctor={} from={} horizonEnd={} reconcileEnd={} "
                        + "created={} updated={} cancelled={} skippedUnavailable={} "
                        + "skippedHoliday={} existing={}",
                clinic.id(), doctorId, today, horizonEnd, reconcileEnd,
                doctorTotals.created, doctorTotals.updated, doctorTotals.cancelled,
                doctorTotals.skippedUnavailable, doctorTotals.skippedHoliday, doctorTotals.existing);
    }

    /** Today in the clinic's own timezone, from the shared clock. */
    private LocalDate clinicToday(Clinic clinic) {
        return LocalDate.now(clock.withZone(clinic.zone()));
    }
}
