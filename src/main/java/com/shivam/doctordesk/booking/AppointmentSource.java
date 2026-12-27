package com.shivam.doctordesk.booking;

/**
 * Where an appointment booking came from, persisted in
 * {@code t_appointment_master.source} (migration V15, issue #34). The
 * database check constraint {@code chk_appointment_source} mirrors these
 * values exactly; keep both in sync when adding a source.
 *
 * <ul>
 *   <li>{@code WHATSAPP} — the patient booked in chat. Every appointment
 *       created before the portal existed is backfilled to this, and it
 *       is the column default.</li>
 *   <li>{@code WALK_IN} — reception added the patient at the desk for a
 *       window today.</li>
 *   <li>{@code PORTAL} — staff booked ahead from the clinic portal
 *       (for example a phone-in).</li>
 * </ul>
 *
 * A portal reschedule keeps the original appointment's source on the
 * replacement row: the source records where the booking originated, and
 * the staff move itself is in the appointment audit trail.
 */
public enum AppointmentSource {

    WHATSAPP,
    WALK_IN,
    PORTAL;

    /** True for sources staff may claim when creating from the portal. */
    public boolean isStaffCreatable() {
        return this == WALK_IN || this == PORTAL;
    }

    public static AppointmentSource fromDb(String value) {
        return value == null ? WHATSAPP : valueOf(value);
    }
}
