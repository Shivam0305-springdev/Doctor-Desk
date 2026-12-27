package com.shivam.doctordesk.auth;

/**
 * Clinic-portal roles (issue #33).
 *
 * <ul>
 *   <li>{@code ADMIN} — clinic owner/manager: everything, including
 *       managing clinic users and their roles.</li>
 *   <li>{@code RECEPTION} — front desk: appointments, slots, schedules,
 *       handoffs for their own clinic; cannot manage users.</li>
 *   <li>{@code DOCTOR} — bound to one doctor record; read access to the
 *       clinic admin API and (for later portal APIs) may only manage
 *       their own schedule, never another doctor's.</li>
 * </ul>
 */
public enum ClinicRole {
    ADMIN,
    RECEPTION,
    DOCTOR;

    /** Spring Security authority name, e.g. {@code ROLE_ADMIN}. */
    public String authority() {
        return "ROLE_" + name();
    }
}
