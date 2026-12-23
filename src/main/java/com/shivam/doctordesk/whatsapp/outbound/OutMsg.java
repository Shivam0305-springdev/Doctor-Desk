package com.shivam.doctordesk.whatsapp.outbound;

import java.util.Map;
import java.util.UUID;

/**
 * Outgoing message content (type plus text or interactive object).
 * OutboundMessenger adds messaging_product and to afterward.
 */
public record OutMsg(String messageType, Map<String, Object> content, UUID appointmentId) {
}
