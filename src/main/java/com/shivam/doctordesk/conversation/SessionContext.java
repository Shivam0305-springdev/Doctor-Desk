package com.shivam.doctordesk.conversation;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Context retained between booking-flow steps (t_chat_sessions.context_json).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionContext(String doctorId, String date, String windowId) {

    public static SessionContext empty() {
        return new SessionContext(null, null, null);
    }

    public SessionContext withDoctor(UUID id) {
        return new SessionContext(id == null ? null : id.toString(), date, windowId);
    }

    public SessionContext withDate(String isoDate) {
        return new SessionContext(doctorId, isoDate, windowId);
    }

    public SessionContext withWindow(String id) {
        return new SessionContext(doctorId, date, id);
    }
}
