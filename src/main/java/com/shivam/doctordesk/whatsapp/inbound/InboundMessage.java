package com.shivam.doctordesk.whatsapp.inbound;

import java.util.Locale;

import com.shivam.doctordesk.common.Phone;

/**
 * Normalized form of the Meta payload. Update this class if the provider format changes.
 */
public record InboundMessage(String wamid, String fromPhone, Kind kind, String text, String replyId, String msgType) {

    public enum Kind {TEXT, REPLY, UNSUPPORTED}

    /** Returns null when sender or ID is unavailable (for example, users without a "from" field). */
    public static InboundMessage from(WebhookPayload.Message m) {
        if (m == null || m.id() == null || m.from() == null || m.from().isBlank()) {
            return null;
        }
        String phone = Phone.e164(m.from());
        String type = m.type() == null ? "unknown" : m.type();
        InboundMessage unsupported =
                new InboundMessage(m.id(), phone, Kind.UNSUPPORTED, null, null, type.toUpperCase(Locale.ROOT));

        return switch (type) {
            case "text" -> m.text() == null ? unsupported
                    : new InboundMessage(m.id(), phone, Kind.TEXT, m.text().body(), null, "TEXT");
            case "interactive" -> {
                var i = m.interactive();
                var r = i == null ? null : (i.buttonReply() != null ? i.buttonReply() : i.listReply());
                yield r == null ? unsupported
                        : new InboundMessage(m.id(), phone, Kind.REPLY, r.title(), r.id(), "INTERACTIVE");
            }
            case "button" -> m.button() == null ? unsupported
                    : new InboundMessage(m.id(), phone, Kind.REPLY, m.button().text(), m.button().payload(), "BUTTON");
            default -> unsupported;
        };
    }
}
