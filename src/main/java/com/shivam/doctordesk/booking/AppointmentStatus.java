package com.shivam.doctordesk.booking;

import java.util.EnumSet;
import java.util.Set;

/**
 * Appointment status model persisted in {@code t_appointment_master.status}.
 * The database check constraint {@code chk_appointment_status} (migration V5)
 * mirrors these values exactly; keep both in sync when adding a status.
 */
public enum AppointmentStatus {

    BOOKED_EXPECTED,
    OVERFLOW_REVIEW,
    CONFIRMED,
    /** Doctor became unavailable; the patient must reschedule or cancel. Never auto-cancelled. */
    RESCHEDULE_REQUIRED,
    CANCELLED,
    COMPLETED,
    NO_SHOW;

    /** Statuses that hold a seat and count as the patient's active appointment. */
    private static final Set<AppointmentStatus> ACTIVE = EnumSet.of(BOOKED_EXPECTED, CONFIRMED);

    /**
     * Statuses the patient may still cancel, returning the held seat exactly
     * once. Wider than {@link #ACTIVE}: an appointment marked
     * {@code RESCHEDULE_REQUIRED} by a doctor-unavailability notice still holds
     * its seat and must be cancellable from that notice's button (issue #15),
     * even though it no longer counts as an active/upcoming appointment.
     * Completed, no-show, overflow-review and already-cancelled appointments
     * are stale for cancellation and are never modified by it.
     */
    private static final Set<AppointmentStatus> CANCELLABLE =
            EnumSet.of(BOOKED_EXPECTED, CONFIRMED, RESCHEDULE_REQUIRED);

    /**
     * Statuses reception may move an appointment to from the clinic
     * portal (issue #34). Staff never set {@code BOOKED_EXPECTED},
     * {@code OVERFLOW_REVIEW} or {@code RESCHEDULE_REQUIRED} by hand:
     * those are produced by booking and doctor-unavailability flows.
     */
    private static final Set<AppointmentStatus> STAFF_TARGETS =
            EnumSet.of(CONFIRMED, COMPLETED, NO_SHOW, CANCELLED);

    public boolean isActive() {
        return ACTIVE.contains(this);
    }

    /** True when no further transition is possible. */
    public boolean isTerminal() {
        return this == CANCELLED || this == COMPLETED || this == NO_SHOW;
    }

    /** True when staff may request this status from the portal at all. */
    public boolean isStaffTarget() {
        return STAFF_TARGETS.contains(this);
    }

    /**
     * Portal state machine (issue #34): may staff move an appointment
     * from this status to {@code target}?
     *
     * <ul>
     *   <li>{@code BOOKED_EXPECTED} (patient expected) may be confirmed
     *       on arrival, completed, marked no-show, or cancelled.</li>
     *   <li>{@code CONFIRMED} (arrived) may be completed, marked
     *       no-show, or cancelled — never sent back to expected.</li>
     *   <li>{@code RESCHEDULE_REQUIRED} (doctor unavailable) may only be
     *       cancelled by staff; moving it is the reschedule action, and
     *       confirming/completing it would pretend the visit can happen.</li>
     *   <li>{@code OVERFLOW_REVIEW} may be accepted ({@code CONFIRMED})
     *       or rejected ({@code CANCELLED}) by staff review.</li>
     *   <li>Terminal statuses ({@code CANCELLED}, {@code COMPLETED},
     *       {@code NO_SHOW}) never move again, so a double-cancel is an
     *       invalid transition rather than a second seat return.</li>
     * </ul>
     *
     * Same-status requests are invalid transitions too (no silent
     * no-ops), so the audit trail only ever records real changes.
     */
    public boolean canTransitionTo(AppointmentStatus target) {
        if (target == null || target == this || !target.isStaffTarget()) {
            return false;
        }
        return switch (this) {
            case BOOKED_EXPECTED -> true;
            case CONFIRMED -> target != CONFIRMED;
            case RESCHEDULE_REQUIRED, OVERFLOW_REVIEW ->
                    (target == CONFIRMED && this == OVERFLOW_REVIEW) || target == CANCELLED;
            case CANCELLED, COMPLETED, NO_SHOW -> false;
        };
    }

    /**
     * True when staff may still reschedule this appointment to another
     * window from the portal (issue #34): the patient is still expected,
     * already arrived, or waiting on a move after doctor unavailability.
     * Overflow-review and terminal appointments cannot be moved.
     */
    public boolean isPortalReschedulable() {
        return this == BOOKED_EXPECTED || this == CONFIRMED || this == RESCHEDULE_REQUIRED;
    }

    /** True when a patient cancellation may still move this appointment to {@code CANCELLED}. */
    public boolean isCancellable() {
        return CANCELLABLE.contains(this);
    }

    /** True when the appointment is waiting on a patient decision (reschedule or cancel). */
    public boolean requiresPatientAction() {
        return this == RESCHEDULE_REQUIRED;
    }

    public static AppointmentStatus fromDb(String value) {
        return value == null ? null : valueOf(value);
    }
}
