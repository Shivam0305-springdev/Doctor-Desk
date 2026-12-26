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

    public boolean isActive() {
        return ACTIVE.contains(this);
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
