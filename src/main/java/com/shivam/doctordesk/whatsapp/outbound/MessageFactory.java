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

    /**
     * Text that still goes out to an opted-out patient (issue #38): only
     * the STOP confirmation and the emergency safety reply. Never use
     * this for reminders, notifications or staff replies.
     */
    public static OutMsg textExemptFromOptOut(String body) {
        return new OutMsg("TEXT",
                Map.of("type", "text", "text", Map.of("preview_url", false, "body", cut(body, 4096))),
                null, true);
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

    /**
     * Approved template message (issue #23), for use outside the 24-hour customer-service
     * window. {@code bodyParams} fill the template body's {@code {{1}}, {{2}}, ...}
     * placeholders in order; {@code buttonPayloads} are the quick-reply payloads returned
     * to the webhook when the patient taps each template button, in button order. The
     * button labels themselves live in the Meta-approved template, not in this payload.
     * Blank names, languages, parameters or payloads fail fast here instead of failing
     * at Meta after the outbound row is written.
     */
    public static OutMsg template(String name, String language, List<String> bodyParams,
                                  List<String> buttonPayloads) {
        return template(name, language, bodyParams, buttonPayloads, null);
    }

    public static OutMsg template(String name, String language, List<String> bodyParams,
                                  List<String> buttonPayloads, UUID appointmentId) {
        requireText(name, "template name");
        requireText(language, "template language");

        List<Map<String, Object>> components = new ArrayList<>();
        List<String> params = bodyParams == null ? List.of() : bodyParams;
        if (!params.isEmpty()) {
            List<Map<String, Object>> parameters = new ArrayList<>();
            for (String param : params) {
                requireText(param, "template body parameter");
                parameters.add(Map.of("type", "text", "text", param));
            }
            components.add(Map.of("type", "body", "parameters", parameters));
        }
        List<String> payloads = buttonPayloads == null ? List.of() : buttonPayloads;
        for (int i = 0; i < payloads.size(); i++) {
            requireText(payloads.get(i), "template button payload");
            Map<String, Object> button = new LinkedHashMap<>();
            button.put("type", "button");
            button.put("sub_type", "quick_reply");
            button.put("index", String.valueOf(i));
            button.put("parameters", List.of(Map.of("type", "payload", "payload", payloads.get(i))));
            components.add(button);
        }

        Map<String, Object> template = new LinkedHashMap<>();
        template.put("name", name.trim());
        template.put("language", Map.of("code", language.trim()));
        if (!components.isEmpty()) {
            template.put("components", components);
        }
        return new OutMsg("TEMPLATE", Map.of("type", "template", "template", template), appointmentId);
    }

    private static void requireText(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(what + " must not be blank");
        }
    }

    static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }
}
