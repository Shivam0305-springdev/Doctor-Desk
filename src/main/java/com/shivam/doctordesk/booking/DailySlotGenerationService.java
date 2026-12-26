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

/**
 * Daily slot-window generation that skips unavailable ranges (issue #22,
 * parent feature #13).
 *
 * <p>There is no schedule-template table or scheduled job yet (that is issue
 * #32), so the caller supplies one doctor's window schedule for one
 * clinic-local date and this service persists it into {@code t_slot_windows}.
 * A future template/scheduler layer can call {@link #generateForDay} once per
 * doctor and day without changing the unavailability rules enforced here.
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
    public record WindowSpec(String code, LocalTime start, LocalTime end, int capacity) {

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
