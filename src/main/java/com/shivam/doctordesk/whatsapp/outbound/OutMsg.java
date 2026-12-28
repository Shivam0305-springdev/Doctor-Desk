package com.shivam.doctordesk.whatsapp.outbound;

import java.util.Map;
import java.util.UUID;

/**
 * Outgoing message content (type plus text or interactive object).
 * OutboundMessenger adds messaging_product and to afterward.
 *
 * <p>{@code optOutExempt} marks the few patient-bound messages that must
 * still go out after a STOP (issue #38): the STOP confirmation itself
 * and the emergency safety reply. Everything else to an opted-out
 * patient is blocked in {@link OutboundMessenger}. Staff-bound sends
 * (handoff alerts, password resets) use
 * {@link OutboundMessenger#sendToStaff} instead and never consult the
 * patient opt-out flag.
 */
public record OutMsg(String messageType, Map<String, Object> content, UUID appointmentId,
                     boolean optOutExempt) {

    /** A normal patient-bound message: blocked when the patient opted out. */
    public OutMsg(String messageType, Map<String, Object> content, UUID appointmentId) {
        this(messageType, content, appointmentId, false);
    }
}
