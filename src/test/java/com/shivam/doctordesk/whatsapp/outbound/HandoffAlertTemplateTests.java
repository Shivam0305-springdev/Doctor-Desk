package com.shivam.doctordesk.whatsapp.outbound;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Staff handoff alert message forms (issue #25): the approved Utility
 * template used outside the staff number's 24-hour window, and the
 * free-form text used inside it. Both carry clinic, patient name + full
 * phone, reason, last message, timestamp and appointment context;
 * template parameters are flattened to Meta's single-line rules.
 */
class HandoffAlertTemplateTests {

    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final Instant OPENED = Instant.parse("2026-12-27T10:00:00Z");

    private Episode episode(String summary) {
        return new Episode(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "+919800000001", "Test Patient", Reason.EMERGENCY, summary,
                null, null, EpisodeStatus.OPEN, OPENED, OPENED, 0,
                OPENED.plusSeconds(900), null, null, null, null, OPENED, OPENED);
    }

    @SuppressWarnings("unchecked")
    private static List<String> templateParams(OutMsg msg) {
        Map<String, Object> template = (Map<String, Object>) msg.content().get("template");
        List<Map<String, Object>> components = (List<Map<String, Object>>) template.get("components");
        List<Map<String, Object>> parameters =
                (List<Map<String, Object>>) components.get(0).get("parameters");
        return parameters.stream().map(p -> (String) p.get("text")).toList();
    }

    @Test
    void templateCarriesFullContextWithDefaultNameAndLanguage() {
        HandoffAlertTemplate template = new HandoffAlertTemplate(null, null);
        assertThat(template.templateName()).isEqualTo("handoff_receptionist_alert_v1");
        assertThat(template.language()).isEqualTo("en");

        OutMsg msg = template.templateMessage("Test Clinic", ZONE,
                episode("chest pain\nsince morning"), NotificationKind.INITIAL, 0);

        assertThat(msg.messageType()).isEqualTo("TEMPLATE");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) msg.content().get("template");
        assertThat(body.get("name")).isEqualTo("handoff_receptionist_alert_v1");
        // Newlines are flattened: Meta rejects multi-line template parameters.
        assertThat(templateParams(msg)).containsExactly(
                "Test Clinic", "Test Patient", "+919800000001", "EMERGENCY keyword",
                "chest pain since morning", "27 Dec 2026, 3:30 PM", "No active appointment");
    }

    @Test
    void escalationReusesTemplateWithReminderMarker() {
        HandoffAlertTemplate template = new HandoffAlertTemplate("custom_alert_v2", "hi");

        OutMsg msg = template.templateMessage("Test Clinic", ZONE,
                episode("fees?"), NotificationKind.ESCALATION, 2);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) msg.content().get("template");
        assertThat(body.get("name")).isEqualTo("custom_alert_v2");
        assertThat(templateParams(msg).get(3))
                .isEqualTo("EMERGENCY keyword (reminder 2, still waiting)");
    }

    @Test
    void textFormMarksEscalationsAndKeepsMessageAsWritten() {
        HandoffAlertTemplate template = new HandoffAlertTemplate(null, null);

        OutMsg msg = template.textMessage("Test Clinic", ZONE,
                episode("line one\nline two"), NotificationKind.ESCALATION, 1);

        assertThat(msg.messageType()).isEqualTo("TEXT");
        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) msg.content().get("text");
        assertThat((String) text.get("body"))
                .startsWith("Reminder 1: patient still waiting for reception — Test Clinic")
                .contains("Phone: +919800000001")
                .contains("Last message: line one\nline two")
                .contains("Appointment: No active appointment");
    }
}
