package com.shivam.doctordesk.conversation;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Context retained between booking-flow steps (t_chat_sessions.context_json).
 *
 * <p>{@code rescheduleAppointmentId} is set only while the patient is moving
 * an affected ({@code RESCHEDULE_REQUIRED}) appointment from the
 * doctor-unavailability notice (issue #17): it names the original appointment
 * that must be cancelled atomically with the replacement booking at confirm
 * time, and it is cleared with the rest of the context when the flow ends.
 * Sessions written before the field existed deserialise it as {@code null}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionContext(String doctorId, String date, String windowId,
                             String rescheduleAppointmentId) {

    /** Compatibility constructor for a plain (non-reschedule) booking flow. */
    public SessionContext(String doctorId, String date, String windowId) {
        this(doctorId, date, windowId, null);
    }

    public static SessionContext empty() {
        return new SessionContext(null, null, null, null);
    }

    public SessionContext withDoctor(UUID id) {
        return new SessionContext(id == null ? null : id.toString(), date, windowId,
                rescheduleAppointmentId);
    }

    public SessionContext withDate(String isoDate) {
        return new SessionContext(doctorId, isoDate, windowId, rescheduleAppointmentId);
    }

    public SessionContext withWindow(String id) {
        return new SessionContext(doctorId, date, id, rescheduleAppointmentId);
    }

    public SessionContext withRescheduleAppointment(UUID id) {
        return new SessionContext(doctorId, date, windowId, id == null ? null : id.toString());
    }
}
