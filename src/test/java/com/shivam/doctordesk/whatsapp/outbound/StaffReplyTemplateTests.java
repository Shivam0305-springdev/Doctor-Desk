package com.shivam.doctordesk.whatsapp.outbound;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Staff reply / return-to-bot message forms (issue #26): free-form text
 * inside the 24-hour window, approved template outside it, with Meta
 * parameter flattening. The template name/language/parameter order is
 * the contract documented in docs/WHATSAPP_TEMPLATES.md.
 */
class StaffReplyTemplateTests {

    private final StaffReplyTemplate template = new StaffReplyTemplate(null, null);

    @SuppressWarnings("unchecked")
    private static Map<String, Object> content(OutMsg msg, String key) {
        return (Map<String, Object>) msg.content().get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<String> templateParams(OutMsg msg) {
        Map<String, Object> template = content(msg, "template");
        List<Map<String, Object>> components = (List<Map<String, Object>>) template.get("components");
        List<Map<String, Object>> parameters =
                (List<Map<String, Object>>) components.get(0).get("parameters");
        return parameters.stream().map(p -> (String) p.get("text")).toList();
    }

    @Test
    void defaultsMatchDocumentedTemplate() {
        assertThat(template.templateName()).isEqualTo("handoff_staff_reply_v1");
        assertThat(template.language()).isEqualTo("en");
        assertThat(new StaffReplyTemplate("  ", "").templateName())
                .isEqualTo("handoff_staff_reply_v1");
        assertThat(new StaffReplyTemplate("custom_v2", "hi").templateName()).isEqualTo("custom_v2");
        assertThat(new StaffReplyTemplate("custom_v2", "hi").language()).isEqualTo("hi");
    }

    @Test
    void replyTextIsFreeFormExactlyAsWritten() {
        OutMsg msg = template.replyText("Hello,\nwe are open till 9 PM.");
        assertThat(msg.messageType()).isEqualTo("TEXT");
        assertThat(content(msg, "text").get("body")).isEqualTo("Hello,\nwe are open till 9 PM.");
    }

    @Test
    void replyTemplateFlattensParameters() {
        OutMsg msg = template.replyTemplate("Test Clinic", "Sorry for the delay.\n\tWe are  open till 9 PM.");
        assertThat(msg.messageType()).isEqualTo("TEMPLATE");
        assertThat(content(msg, "template").get("name")).isEqualTo("handoff_staff_reply_v1");
        assertThat(templateParams(msg))
                .containsExactly("Test Clinic", "Sorry for the delay. We are open till 9 PM.");
    }

    @Test
    void returnToBotNoticeBothForms() {
        OutMsg text = template.returnToBotText();
        assertThat(text.messageType()).isEqualTo("TEXT");
        assertThat(content(text, "text").get("body"))
                .isEqualTo("You're back with the booking assistant — type menu anytime.");

        OutMsg templated = template.returnToBotTemplate("Test Clinic");
        assertThat(templated.messageType()).isEqualTo("TEMPLATE");
        assertThat(templateParams(templated)).containsExactly(
                "Test Clinic", "You're back with the booking assistant — type menu anytime.");
    }
}
