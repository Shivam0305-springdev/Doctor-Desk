package com.shivam.doctordesk.handoff;

/** The session id does not exist in this clinic (admin API answers 404). */
public class HandoffSessionNotFoundException extends IllegalArgumentException {

    public HandoffSessionNotFoundException(String message) {
        super(message);
    }
}
