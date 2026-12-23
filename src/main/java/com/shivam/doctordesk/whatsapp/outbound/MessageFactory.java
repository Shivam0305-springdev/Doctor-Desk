package com.shivam.doctordesk.whatsapp.outbound;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * WhatsApp Cloud API message JSON is built here; the rest of the code does not construct JSON.
 * Limits: reply button title 20, max 3 buttons; list max 10 rows, row title 24,
 * row description 72, list button text 20, interactive body 1024.
 */
public final class MessageFactory {

    private MessageFactory() {
    }

    public record Btn(String id, String title) {
    }

    public record Row(String id, String title, String description) {
    }

    public static OutMsg text(String body) {
        return new OutMsg("TEXT",
                Map.of("type", "text", "text", Map.of("preview_url", false, "body", cut(body, 4096))),
                null);
    }

    public static OutMsg buttons(String body, List<Btn> buttons) {
        return buttons(body, buttons, null);
    }

    public static OutMsg buttons(String body, List<Btn> buttons, UUID appointmentId) {
        List<Map<String, Object>> btns = new ArrayList<>();
        for (Btn b : buttons.stream().limit(3).toList()) {
            btns.add(Map.of("type", "reply", "reply", Map.of("id", b.id(), "title", cut(b.title(), 20))));
        }
        Map<String, Object> interactive = Map.of(
                "type", "button",
                "body", Map.of("text", cut(body, 1024)),
                "action", Map.of("buttons", btns));
        return new OutMsg("INTERACTIVE", Map.of("type", "interactive", "interactive", interactive), appointmentId);
    }

    public static OutMsg list(String body, String buttonText, String sectionTitle, List<Row> rows) {
        List<Map<String, Object>> rowMaps = new ArrayList<>();
        for (Row r : rows.stream().limit(10).toList()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("title", cut(r.title(), 24));
            if (r.description() != null && !r.description().isBlank()) {
                m.put("description", cut(r.description(), 72));
            }
            rowMaps.add(m);
        }
        Map<String, Object> section = Map.of("title", cut(sectionTitle, 24), "rows", rowMaps);
        Map<String, Object> interactive = Map.of(
                "type", "list",
                "body", Map.of("text", cut(body, 1024)),
                "action", Map.of("button", cut(buttonText, 20), "sections", List.of(section)));
        return new OutMsg("INTERACTIVE", Map.of("type", "interactive", "interactive", interactive), null);
    }

    static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }
}
