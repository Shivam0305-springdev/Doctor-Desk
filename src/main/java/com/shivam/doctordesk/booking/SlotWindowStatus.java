package com.shivam.doctordesk.booking;

/**
 * Slot-window availability persisted in {@code t_slot_windows.status} together
 * with the {@code is_available} flag (migration V5). Only {@link #AVAILABLE}
 * windows accept new bookings; the database constraint
 * {@code chk_slot_window_availability} keeps the flag and status in sync.
 */
public enum SlotWindowStatus {

    AVAILABLE,
    /** Blocked by clinic staff or by a doctor-unavailability record. */
    BLOCKED,
    UNAVAILABLE,
    CANCELLED;

    public boolean isAvailable() {
        return this == AVAILABLE;
    }

    public static SlotWindowStatus fromDb(String value) {
        return value == null ? AVAILABLE : valueOf(value);
    }
}
