package com.shivam.doctordesk.conversation;

/**
 * Values for t_chat_sessions.state. To add a state, add it here and handle it in ConversationService.
 */
public enum State {
    IDLE,
    AWAITING_DOCTOR,
    AWAITING_DATE,
    AWAITING_WINDOW,
    AWAITING_NAME_CONFIRM,
    AWAITING_NAME_INPUT,
    AWAITING_CONFIRM,
    BOOKED_EXPECTED,
    HUMAN_HANDOFF;

    public boolean inBookingFlow() {
        return this == AWAITING_DOCTOR || this == AWAITING_DATE
                || this == AWAITING_WINDOW || this == AWAITING_NAME_CONFIRM
                || this == AWAITING_NAME_INPUT || this == AWAITING_CONFIRM;
    }

    /** Treat unknown or legacy values (for example, 'CANCELLED') as IDLE. */
    public static State from(String value) {
        if (value == null) {
            return IDLE;
        }
        try {
            return State.valueOf(value);
        } catch (IllegalArgumentException e) {
            return IDLE;
        }
    }
}
