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

    public boolean isActive() {
        return ACTIVE.contains(this);
    }

    /** True when the appointment is waiting on a patient decision (reschedule or cancel). */
    public boolean requiresPatientAction() {
        return this == RESCHEDULE_REQUIRED;
    }

    public static AppointmentStatus fromDb(String value) {
        return value == null ? null : valueOf(value);
    }
}
