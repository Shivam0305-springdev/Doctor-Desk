package com.shivam.doctordesk.admin;

/** A handoff contact/episode id does not exist in the clinic; mapped to 404 (issue #25). */
public class HandoffNotFoundException extends IllegalArgumentException {

    public HandoffNotFoundException(String message) {
        super(message);
    }
}
