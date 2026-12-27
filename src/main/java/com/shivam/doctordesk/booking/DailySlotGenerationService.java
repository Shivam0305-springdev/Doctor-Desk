package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository.GeneratedWindow;

/**
 * Daily slot-window generation that skips unavailable ranges (issue #22,
 * parent feature #13), plus schedule-template reconciliation (issue #32).
 *
 * <p>The caller supplies one doctor's window schedule for one clinic-local
 * date and this service persists it into {@code t_slot_windows}. The
 * template/scheduler layer ({@code ScheduleGenerationService}) derives that
 * schedule from {@code t_doctor_schedule} and calls
 * {@link #reconcileForDay} once per doctor and day; {@link #generateForDay}
 * keeps the original insert-only contract for direct callers.
 *
 * <p>Rules, in order:
 * <ul>
 *   <li>The doctor must be an active doctor of the clinic, and the schedule
 *       must have unique window codes and no overlapping windows.</li>
 *   <li>A window that overlaps an <em>open</em> unavailability record for the
 *       doctor on that date (status {@code DRAFT}, {@code CONFIRMED} or
 *       {@code NOTIFIED}, i.e. anything not {@code CLOSED}) is skipped entirely: a partial-day record
 *       skips only the windows it overlaps, including ones it only partly
 *       covers, and a full-day record skips the whole date. Windows that only
 *       touch the range at a boundary (ending exactly when it starts, or
 *       starting exactly when it ends) are unaffected.</li>
 *   <li>Every other window is inserted as bookable
 *       ({@code is_active}/{@code is_available} true, status
 *       {@code AVAILABLE}, {@code booked_count} 0) unless a window with the
 *       same code already exists for that doctor and date. Existing windows
 *       are never modified, so re-running generation cannot duplicate a
 *       window, reset its {@code booked_count}, change its capacity, or
 *       resurrect a window an unavailability already blocked.</li>
 * </ul>
 *
 * <p>With no unavailability records the whole schedule is generated, exactly
 * as a plain insert-if-absent of each window. The whole day is one
 * transaction: a failure part-way leaves no half-generated day behind.
 */
@Service
public class DailySlotGenerationService {

    /**
     * One window of a doctor's daily schedule, e.g. {@code MORNING_10_11}
     * 10:00-11:00 holding 4 patients. Times are clinic-local and the window
     * is the half-open range {@code [start, end)}.
     */
    public record WindowSpec(String code, LocalTime start, LocalTime end, int capacity,
                             UUID scheduleTemplateId) {

        /** A window not generated from a schedule template (issue #22 callers). */
        public WindowSpec(String code, LocalTime start, LocalTime end, int capacity) {
            this(code, start, end, capacity, null);
        }

        public WindowSpec {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            code = code.trim();
            if (code.isEmpty() || code.length() > 30) {
                throw new IllegalArgumentException(
                        "window code must be 1-30 characters, was '" + code + "'");
            }
            if (!start.isBefore(end)) {
                throw new IllegalArgumentException(
                        "window " + code + " must start before it ends (" + start + "-" + end + ")");
            }
            if (capacity <= 0) {
                throw new IllegalArgumentException(
                        "window " + code + " capacity must be positive, was " + capacity);
            }
        }
    }

    /**
     * Outcome of one day's generation, window codes in start-time order.
     *
     * @param createdWindowCodes            windows inserted by this call
     * @param skippedUnavailableWindowCodes windows not created because an open
     *                                      unavailability overlaps them
     * @param existingWindowCodes           windows left untouched because they
     *                                      already existed for the day
     */
    public record GenerationResult(UUID clinicId, UUID doctorId, LocalDate date,
                                   List<String> createdWindowCodes,
                                   List<String> skippedUnavailableWindowCodes,
                                   List<String> existingWindowCodes) {

        public GenerationResult {
            Objects.requireNonNull(clinicId, "clinicId");
            Objects.requireNonNull(doctorId, "doctorId");
            Objects.requireNonNull(date, "date");
            createdWindowCodes = List.copyOf(
                    Objects.requireNonNull(createdWindowCodes, "createdWindowCodes"));
            skippedUnavailableWindowCodes = List.copyOf(
                    Objects.requireNonNull(skippedUnavailableWindowCodes, "skippedUnavailableWindowCodes"));
            existingWindowCodes = List.copyOf(
                    Objects.requireNonNull(existingWindowCodes, "existingWindowCodes"));
        }

        public int createdCount() {
            return createdWindowCodes.size();
        }

        public int skippedUnavailableCount() {
            return skippedUnavailableWindowCodes.size();
        }

        public int existingCount() {
            return existingWindowCodes.size();
        }
    }

    private final ClinicRepository clinics;
    private final DoctorUnavailabilityRepository unavailability;
    private final SlotWindowRepository slotWindows;

    public DailySlotGenerationService(ClinicRepository clinics,
                                      DoctorUnavailabilityRepository unavailability,
                                      SlotWindowRepository slotWindows) {
        this.clinics = clinics;
        this.unavailability = unavailability;
        this.slotWindows = slotWindows;
    }

    /**
     * Generates {@code schedule} for one doctor on one clinic-local date,
     * skipping every window covered by an open unavailability. An empty
     * schedule (a weekly off day) is a no-op. Safe to re-run: windows that
     * already exist are reported as existing and left exactly as they are.
     *
     * @throws IllegalArgumentException if the doctor is not an active doctor
     *                                  of the clinic, or the schedule has a
     *                                  duplicate window code or overlapping
     *                                  windows
     */
    @Transactional
    public GenerationResult generateForDay(UUID clinicId, UUID doctorId, LocalDate date,
                                           List<WindowSpec> schedule) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(date, "date");
        Objects.requireNonNull(schedule, "schedule");
        List<WindowSpec> windows = validatedInStartOrder(schedule);
        if (clinics.findDoctor(clinicId, doctorId).isEmpty()) {
            throw new IllegalArgumentException(
                    "doctor " + doctorId + " is not an active doctor of clinic " + clinicId);
        }

        List<DoctorUnavailability> open =
                unavailability.findOpenForDoctorOnDate(clinicId, doctorId, date);
        List<String> created = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> existing = new ArrayList<>();
        for (WindowSpec window : windows) {
            if (open.stream().anyMatch(record -> record.overlaps(window.start(), window.end()))) {
                skipped.add(window.code());
            } else if (slotWindows.insertIfAbsent(clinicId, doctorId, date,
                    window.code(), window.start(), window.end(), window.capacity())) {
                created.add(window.code());
            } else {
                existing.add(window.code());
            }
        }
        return new GenerationResult(clinicId, doctorId, date, created, skipped, existing);
    }


    /**
     * Outcome of one day's template reconciliation (issue #32), window codes
     * in start-time order.
     *
     * @param createdWindowCodes            windows inserted by this call
     * @param updatedWindowCodes            existing unbooked windows brought in
     *                                      line with the template (times,
     *                                      capacity, template link, or
     *                                      reactivated after a removal)
     * @param cancelledWindowCodes          generated unbooked windows cancelled
     *                                      because they are no longer wanted
     *                                      (template removed, holiday, or an
     *                                      unavailable range now covers them)
     * @param skippedUnavailableWindowCodes desired windows not created because
     *                                      an open unavailability overlaps them
     * @param skippedHolidayWindowCodes     desired windows not created because
     *                                      the clinic is closed that day
     * @param existingWindowCodes           windows left exactly as they were:
     *                                      already matching the template,
     *                                      booked, or blocked by unavailability
     */
    public record ReconciliationResult(UUID clinicId, UUID doctorId, LocalDate date,
                                       List<String> createdWindowCodes,
                                       List<String> updatedWindowCodes,
                                       List<String> cancelledWindowCodes,
                                       List<String> skippedUnavailableWindowCodes,
                                       List<String> skippedHolidayWindowCodes,
                                       List<String> existingWindowCodes) {

        public ReconciliationResult {
            Objects.requireNonNull(clinicId, "clinicId");
            Objects.requireNonNull(doctorId, "doctorId");
            Objects.requireNonNull(date, "date");
            createdWindowCodes = List.copyOf(
                    Objects.requireNonNull(createdWindowCodes, "createdWindowCodes"));
            updatedWindowCodes = List.copyOf(
                    Objects.requireNonNull(updatedWindowCodes, "updatedWindowCodes"));
            cancelledWindowCodes = List.copyOf(
                    Objects.requireNonNull(cancelledWindowCodes, "cancelledWindowCodes"));
            skippedUnavailableWindowCodes = List.copyOf(
                    Objects.requireNonNull(skippedUnavailableWindowCodes, "skippedUnavailableWindowCodes"));
            skippedHolidayWindowCodes = List.copyOf(
                    Objects.requireNonNull(skippedHolidayWindowCodes, "skippedHolidayWindowCodes"));
            existingWindowCodes = List.copyOf(
                    Objects.requireNonNull(existingWindowCodes, "existingWindowCodes"));
        }

        public int createdCount() {
            return createdWindowCodes.size();
        }

        public int updatedCount() {
            return updatedWindowCodes.size();
        }

        public int cancelledCount() {
            return cancelledWindowCodes.size();
        }

        public int skippedUnavailableCount() {
            return skippedUnavailableWindowCodes.size();
        }

        public int skippedHolidayCount() {
            return skippedHolidayWindowCodes.size();
        }

        public int existingCount() {
            return existingWindowCodes.size();
        }
    }

    /**
     * Reconciles one doctor's generated windows for one clinic-local date
     * with the windows their schedule templates say should exist that day
     * (issue #32). This is the template-change contract:
     *
     * <ul>
     *   <li>Missing desired windows are inserted bookable (insert-if-absent,
     *       linked to their template), unless {@code clinicClosed} (a clinic
     *       holiday) or an open unavailability overlaps them, in which case
     *       they are skipped and reported as such.</li>
     *   <li>An existing <em>unbooked</em> window with a desired code is
     *       brought in line with the template — capacity/timing changes apply
     *       to it, a seed/manual window is adopted (template link set), and a
     *       window an earlier removal cancelled is reactivated. A window
     *       already matching is left untouched, so re-runs are no-ops.</li>
     *   <li>A generated unbooked window that is no longer desired (template
     *       removed/deactivated/effective range ended, holiday, or now
     *       covered by an unavailable range) is cancelled
     *       ({@code status = CANCELLED}, unbookable).</li>
     *   <li>A <em>booked</em> window (seats taken or a live appointment) is
     *       never modified or cancelled, whatever the template now says; a
     *       window blocked by unavailability is likewise left blocked.
     *       Seed/manual windows with no template link and no matching desired
     *       code are not generation's to touch.</li>
     * </ul>
     *
     * <p>{@code createMissing} is false beyond the generation horizon: the
     * day is still reconciled (updates/cancellations) so a template change
     * reaches windows generated under a previously longer horizon, but no new
     * windows are created there. The whole day is one transaction.
     *
     * @throws IllegalArgumentException if the doctor is not an active doctor
     *                                  of the clinic, or the schedule has a
     *                                  duplicate window code or overlapping
     *                                  windows
     */
    @Transactional
    public ReconciliationResult reconcileForDay(UUID clinicId, UUID doctorId, LocalDate date,
                                                List<WindowSpec> schedule, boolean clinicClosed,
                                                boolean createMissing) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(date, "date");
        Objects.requireNonNull(schedule, "schedule");
        List<WindowSpec> windows = validatedInStartOrder(schedule);
        if (clinics.findDoctor(clinicId, doctorId).isEmpty()) {
            throw new IllegalArgumentException(
                    "doctor " + doctorId + " is not an active doctor of clinic " + clinicId);
        }

        List<DoctorUnavailability> open =
                unavailability.findOpenForDoctorOnDate(clinicId, doctorId, date);
        java.util.Map<String, GeneratedWindow> existingByCode = new java.util.HashMap<>();
        for (GeneratedWindow existing : slotWindows.findForDoctorInRange(clinicId, doctorId, date, date)) {
            existingByCode.put(existing.windowCode(), existing);
        }

        List<String> created = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> cancelled = new ArrayList<>();
        List<String> skippedUnavailable = new ArrayList<>();
        List<String> skippedHoliday = new ArrayList<>();
        List<String> existingCodes = new ArrayList<>();
        Set<String> desiredCodes = new HashSet<>();

        for (WindowSpec window : windows) {
            desiredCodes.add(window.code());
            GeneratedWindow existing = existingByCode.get(window.code());
            boolean unavailable = open.stream()
                    .anyMatch(record -> record.overlaps(window.start(), window.end()));
            if (clinicClosed || unavailable) {
                (clinicClosed ? skippedHoliday : skippedUnavailable).add(window.code());
                // A previously generated, still-bookable window must stop
                // being offered; booked/blocked ones keep their state.
                if (existing != null && existing.scheduleTemplateId() != null
                        && !existing.manualOverride()
                        && slotWindows.cancelUnbookedWindow(existing.id())) {
                    cancelled.add(window.code());
                }
                continue;
            }
            if (existing == null) {
                if (!createMissing) {
                    existingCodes.add(window.code());
                } else if (slotWindows.insertIfAbsent(clinicId, doctorId, date, window.code(),
                        window.start(), window.end(), window.capacity(),
                        window.scheduleTemplateId())) {
                    created.add(window.code());
                } else {
                    // Lost a race with a concurrent generator; its window stands.
                    existingCodes.add(window.code());
                }
                continue;
            }
            if (existing.manualOverride() || existing.isBooked()
                    || "BLOCKED".equals(existing.status())
                    || "UNAVAILABLE".equals(existing.status())) {
                existingCodes.add(window.code());
            } else if (matches(existing, window)) {
                existingCodes.add(window.code());
            } else if (slotWindows.updateUnbookedWindow(existing.id(),
                    window.scheduleTemplateId(), window.start(), window.end(), window.capacity())) {
                updated.add(window.code());
            } else {
                // Booked between the read and the update; the SQL guard kept it safe.
                existingCodes.add(window.code());
            }
        }

        // Generated windows the templates no longer want on this date.
        for (GeneratedWindow existing : existingByCode.values()) {
            if (existing.scheduleTemplateId() == null || existing.manualOverride()
                    || desiredCodes.contains(existing.windowCode())) {
                continue;
            }
            if (slotWindows.cancelUnbookedWindow(existing.id())) {
                cancelled.add(existing.windowCode());
            }
        }
        cancelled.sort(String::compareTo);

        return new ReconciliationResult(clinicId, doctorId, date, created, updated, cancelled,
                skippedUnavailable, skippedHoliday, existingCodes);
    }

    /** True when the existing window already is exactly what the template wants. */
    private static boolean matches(GeneratedWindow existing, WindowSpec window) {
        return existing.active() && existing.available()
                && "AVAILABLE".equals(existing.status())
                && existing.start().equals(window.start())
                && existing.end().equals(window.end())
                && existing.capacity() == window.capacity()
                && Objects.equals(existing.scheduleTemplateId(), window.scheduleTemplateId());
    }

    /**
     * Returns the schedule sorted by start time after rejecting null entries,
     * duplicate codes and overlapping windows. Adjacent windows (one ending
     * exactly when the next starts) are fine.
     */
    private static List<WindowSpec> validatedInStartOrder(List<WindowSpec> schedule) {
        List<WindowSpec> windows = new ArrayList<>(schedule.size());
        Set<String> codes = new HashSet<>();
        for (WindowSpec window : schedule) {
            Objects.requireNonNull(window, "schedule window");
            if (!codes.add(window.code())) {
                throw new IllegalArgumentException("duplicate window code in schedule: " + window.code());
            }
            windows.add(window);
        }
        windows.sort(Comparator.comparing(WindowSpec::start).thenComparing(WindowSpec::end));
        for (int i = 1; i < windows.size(); i++) {
            WindowSpec previous = windows.get(i - 1);
            WindowSpec current = windows.get(i);
            if (current.start().isBefore(previous.end())) {
                throw new IllegalArgumentException("schedule windows " + previous.code() + " ("
                        + previous.start() + "-" + previous.end() + ") and " + current.code() + " ("
                        + current.start() + "-" + current.end() + ") overlap");
            }
        }
        return windows;
    }
}
