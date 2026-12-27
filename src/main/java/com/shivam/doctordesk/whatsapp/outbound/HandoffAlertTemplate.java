package com.shivam.doctordesk.whatsapp.outbound;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;

/**
 * Builds the receptionist handoff alert (issue #25) in its two forms:
 *
 * <ul>
 *   <li><b>Free-form text</b> — only when the staff number messaged the
 *       clinic within Meta's 24-hour customer-service window.</li>
 *   <li><b>Approved Utility template</b> ({@code handoff_receptionist_alert_v1}
 *       by default) — required outside that window, which is the normal
 *       case for a staff number that never chats with the clinic bot. The
 *       template must exist and be approved in Meta before any such send
 *       can succeed; see {@code docs/WHATSAPP_TEMPLATES.md} for the exact
 *       name, language and body to create. Until approval, sends fail at
 *       Meta and the notification row records the failure — visible, never
 *       silent.</li>
 * </ul>
 *
 * <p>Both forms carry the same content: clinic, patient name and full
 * phone (full only in this staff message; application logs always mask),
 * handoff reason, last patient message summary, clinic-local timestamp,
 * and any active appointment context. Template parameters cannot contain
 * newlines/tabs or long runs of spaces (Meta rejects them), so parameter
 * values are flattened and truncated here; the text form keeps the
 * patient's message as written (truncated).
 */
@Component
public class HandoffAlertTemplate {

    public static final String DEFAULT_NAME = "handoff_receptionist_alert_v1";
    public static final String DEFAULT_LANGUAGE = "en";

    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", Locale.ENGLISH);
    private static final int MAX_SUMMARY_CHARS = 300;
    private static final int MAX_PARAM_CHARS = 500;

    private final String templateName;
    private final String language;

    public HandoffAlertTemplate(
            @Value("${whatsapp.templates.handoff-alert.name:handoff_receptionist_alert_v1}")
            String templateName,
            @Value("${whatsapp.templates.handoff-alert.language:en}")
            String language) {
        this.templateName = blankToDefault(templateName, DEFAULT_NAME);
        this.language = blankToDefault(language, DEFAULT_LANGUAGE);
    }

    public String templateName() {
        return templateName;
    }

    public String language() {
        return language;
    }

    /** Human-readable reason label used in both message forms. */
    public static String reasonLabel(Reason reason) {
        return switch (reason) {
            case RECEPTION_COMMAND -> "Patient asked for reception";
            case UNRECOGNISED_TEXT -> "Unrecognised message";
            case UNSUPPORTED_MEDIA -> "Unsupported media (image/voice/location)";
            case EMERGENCY -> "EMERGENCY keyword";
        };
    }

    /**
     * Free-form text alert for a staff number inside the 24-hour window.
     * {@code kind}/{@code escalationNumber} mark re-notifies so staff can
     * tell a first alert from an escalation at a glance.
     */
    public OutMsg textMessage(String clinicName, ZoneId clinicZone, Episode episode,
                              NotificationKind kind, int escalationNumber) {
        StringBuilder body = new StringBuilder();
        body.append(kind == NotificationKind.ESCALATION
                ? "Reminder " + escalationNumber + ": patient still waiting for reception"
                : "Patient needs reception");
        body.append(" — ").append(clinicName).append('\n');
        body.append("Patient: ").append(patientLabel(episode)).append('\n');
        body.append("Phone: ").append(episode.patientPhone()).append('\n');
        body.append("Reason: ").append(reasonLabel(episode.reason())).append('\n');
        body.append("Last message: ").append(summaryOrPlaceholder(episode)).append('\n');
        body.append("Time: ").append(timestamp(episode.openedAt(), clinicZone)).append('\n');
        body.append("Appointment: ").append(appointmentOrNone(episode)).append('\n');
        body.append("Please reply to the patient on WhatsApp.");
        return MessageFactory.text(body.toString());
    }

    /**
     * Approved-template alert for a staff number outside the 24-hour
     * window. Body parameters, in template order: {{1}} clinic name,
     * {{2}} patient name, {{3}} patient phone, {{4}} reason,
     * {{5}} last message summary, {{6}} timestamp (clinic-local),
     * {{7}} active appointment context. Escalations reuse the same
     * template with the reminder marker folded into {{4}}, so only one
     * template needs Meta approval.
     */
    public OutMsg templateMessage(String clinicName, ZoneId clinicZone, Episode episode,
                                  NotificationKind kind, int escalationNumber) {
        String reason = reasonLabel(episode.reason())
                + (kind == NotificationKind.ESCALATION ? " (reminder " + escalationNumber + ", still waiting)" : "");
        return MessageFactory.template(templateName, language,
                List.of(
                        param(clinicName),
                        param(patientLabel(episode)),
                        param(episode.patientPhone()),
                        param(reason),
                        param(summaryOrPlaceholder(episode)),
                        param(timestamp(episode.openedAt(), clinicZone)),
                        param(appointmentOrNone(episode))),
                List.of(),
                episode.activeAppointmentId());
    }

    private static String patientLabel(Episode episode) {
        String name = episode.patientName();
        return name == null || name.isBlank() ? "Unknown name" : name.strip();
    }

    private static String summaryOrPlaceholder(Episode episode) {
        String summary = episode.lastMessageSummary();
        if (summary == null || summary.isBlank()) {
            return "(no text message)";
        }
        String trimmed = summary.strip();
        return trimmed.length() <= MAX_SUMMARY_CHARS
                ? trimmed : trimmed.substring(0, MAX_SUMMARY_CHARS - 1) + "…";
    }

    private static String appointmentOrNone(Episode episode) {
        String summary = episode.appointmentSummary();
        return summary == null || summary.isBlank() ? "No active appointment" : summary.strip();
    }

    private static String timestamp(Instant openedAt, ZoneId clinicZone) {
        Objects.requireNonNull(openedAt, "openedAt");
        ZoneId zone = clinicZone == null ? ZoneId.of("Asia/Kolkata") : clinicZone;
        return TIMESTAMP.format(openedAt.atZone(zone));
    }

    /** Meta template parameters: single line, no tabs, bounded length, never blank. */
    private static String param(String value) {
        String flattened = value == null ? "" : value.replaceAll("\\s+", " ").strip();
        if (flattened.isEmpty()) {
            flattened = "-";
        }
        return flattened.length() <= MAX_PARAM_CHARS
                ? flattened : flattened.substring(0, MAX_PARAM_CHARS - 1) + "…";
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
