package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;

/**
 * Atomic doctor-unavailability preview (issue #20, parent feature #13).
 *
 * <p>Creating (or applying) an unavailability does three things in a single
 * transaction: it persists the record in {@link Status#DRAFT}, deactivates
 * every slot window of the doctor that overlaps the unavailable range, and
 * moves eligible appointments ({@link AppointmentStatus#BOOKED_EXPECTED} /
 * {@link AppointmentStatus#CONFIRMED}) in those windows to
 * {@link AppointmentStatus#RESCHEDULE_REQUIRED}. Completed, no-show,
 * cancelled and overflow-review appointments are left untouched, and no
 * appointment is ever cancelled silently.
 *
 * <p>The returned {@link Preview} carries the counts and affected
 * appointment identifiers staff need for the confirmation step. This service
 * sends no notification; notifying patients is a later, separately confirmed
 * step, so the record stays {@code DRAFT} until then.
 *
 * <p>Windows are deactivated before appointments are inspected. The window
 * update takes the row locks that a concurrent booking's seat update also
 * needs, so a booking either commits first (and its appointment is then seen
 * and marked here) or waits and re-checks the deactivated window afterwards
 * and fails. After this transaction commits, no new booking can take an
 * affected window.
 */
@Service
public class UnavailabilityService {

    /**
     * Impact of an unavailability, for the staff confirmation step.
     *
     * @param unavailability               the persisted record (still {@code DRAFT})
     * @param affectedWindowIds            every window overlapping the range, in start-time order
     * @param affectedAppointmentIds       appointments now {@code RESCHEDULE_REQUIRED} in those
     *                                     windows, in window start-time / queue order; this is
     *                                     the list a later confirmation step would notify
     * @param newlyBlockedWindowCount      windows deactivated by this call (0 on a repeat preview)
     * @param newlyMarkedAppointmentCount  appointments moved to {@code RESCHEDULE_REQUIRED} by
     *                                     this call (0 on a repeat preview)
     */
    public record Preview(DoctorUnavailability unavailability,
                          List<UUID> affectedWindowIds,
                          List<UUID> affectedAppointmentIds,
                          int newlyBlockedWindowCount,
                          int newlyMarkedAppointmentCount) {

        public Preview {
            Objects.requireNonNull(unavailability, "unavailability");
            affectedWindowIds = List.copyOf(Objects.requireNonNull(affectedWindowIds, "affectedWindowIds"));
            affectedAppointmentIds = List.copyOf(
                    Objects.requireNonNull(affectedAppointmentIds, "affectedAppointmentIds"));
        }

        public int affectedWindowCount() {
            return affectedWindowIds.size();
        }

        /** Patients staff would notify on confirmation. */
        public int affectedAppointmentCount() {
            return affectedAppointmentIds.size();
        }

        public boolean isFullDay() {
            return unavailability.isFullDay();
        }
    }

    private final DoctorUnavailabilityRepository unavailability;
    private final ClinicRepository clinics;

    public UnavailabilityService(DoctorUnavailabilityRepository unavailability, ClinicRepository clinics) {
        this.unavailability = unavailability;
        this.clinics = clinics;
    }

    /**
     * Creates a {@code DRAFT} unavailability and atomically applies its impact:
     * affected windows are deactivated and eligible appointments are marked
     * {@code RESCHEDULE_REQUIRED}. A null {@code fromTime}/{@code toTime} pair
     * means the full day; a partial range affects every window it overlaps,
     * including windows it only partly covers.
     *
     * @throws IllegalArgumentException if the time range is invalid or the doctor
     *                                  is not an active doctor of the clinic
     */
    @Transactional
    public Preview createPreview(UUID clinicId, UUID doctorId, LocalDate unavailableDate,
                                 LocalTime fromTime, LocalTime toTime, Kind kind,
                                 String reasonInternal, String createdBy) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(unavailableDate, "unavailableDate");
        Objects.requireNonNull(kind, "kind");
        if (clinics.findDoctor(clinicId, doctorId).isEmpty()) {
            throw new IllegalArgumentException(
                    "doctor " + doctorId + " is not an active doctor of clinic " + clinicId);
        }
        DoctorUnavailability record = unavailability.insert(clinicId, doctorId, unavailableDate,
                fromTime, toTime, kind, reasonInternal, createdBy);
        return applyImpact(record);
    }

    /**
     * Applies the impact of an already-created {@code DRAFT} unavailability and
     * returns its preview. Repeating the call while the record is still
     * {@code DRAFT} is safe: already-blocked windows and already-marked
     * appointments are reported again, with zero newly-changed counts, so a
     * double submit cannot double-apply the impact.
     *
     * @throws IllegalArgumentException if no such unavailability exists in the clinic
     * @throws IllegalStateException    if the record is no longer {@code DRAFT}
     *                                  (already notified or closed)
     */
    @Transactional
    public Preview applyPreview(UUID clinicId, UUID unavailabilityId) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(unavailabilityId, "unavailabilityId");
        DoctorUnavailability record = unavailability.findByIdForUpdate(clinicId, unavailabilityId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "unavailability " + unavailabilityId + " not found in clinic " + clinicId));
        if (record.status() != Status.DRAFT) {
            throw new IllegalStateException(
                    "unavailability " + unavailabilityId + " is " + record.status()
                            + "; only a DRAFT unavailability can be previewed");
        }
        return applyImpact(record);
    }

    /**
     * Blocks first, then marks: see the class javadoc for why this order makes
     * the preview race-safe against concurrent bookings. Runs inside the
     * caller's transaction, so window deactivation, appointment marking and
     * (for {@link #createPreview}) the record insert commit or roll back
     * together.
     */
    private Preview applyImpact(DoctorUnavailability record) {
        int newlyBlocked = unavailability.blockAffectedWindows(record);
        List<UUID> affectedWindowIds = unavailability.findAffectedWindows(record).stream()
                .map(DoctorUnavailabilityRepository.AffectedWindow::id)
                .toList();
        int newlyMarked = unavailability.markEligibleAppointmentsRescheduleRequired(record);
        List<UUID> affectedAppointmentIds = unavailability.findRescheduleRequiredAppointmentIds(record);
        return new Preview(record, affectedWindowIds, affectedAppointmentIds, newlyBlocked, newlyMarked);
    }
}
