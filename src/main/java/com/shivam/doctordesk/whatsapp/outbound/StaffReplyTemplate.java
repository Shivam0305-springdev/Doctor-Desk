package com.shivam.doctordesk.whatsapp.outbound;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Builds the patient-facing staff messages of issue #26 in their two forms:
 *
 * <ul>
 *   <li><b>Free-form text</b> — only while the patient is inside Meta's
 *       24-hour customer-service window (they messaged the clinic within
 *       the last 24 hours; the window is checked against the inbound log,
 *       never assumed). The staff reply goes out exactly as written, from
 *       the clinic number, through the idempotent
 *       {@link OutboundMessenger} path.</li>
 *   <li><b>Approved Utility template</b> ({@code handoff_staff_reply_v1} by
 *       default) — required outside that window, e.g. staff replying to a
 *       handoff the patient opened more than a day ago. The template must
 *       exist and be approved in Meta before such a send can succeed; see
 *       {@code docs/WHATSAPP_TEMPLATES.md} for the exact name, language and
 *       body to create. Until approval, sends fail at Meta and the staff
 *       action row records the failure — visible and retryable with the
 *       same Idempotency-Key, never silent.</li>
 * </ul>
 *
 * <p>The return-to-bot notice reuses the same template outside the window
 * (its text is the {@code {{2}}} parameter), so only one new template
 * needs Meta approval. Template parameters cannot contain newlines/tabs
 * or long runs of spaces (Meta rejects them), so the staff text is
 * flattened and truncated in the template form; the audit row keeps the
 * reply exactly as staff wrote it.
 */
@Component
public class StaffReplyTemplate {

    public static final String DEFAULT_NAME = "handoff_staff_reply_v1";
    public static final String DEFAULT_LANGUAGE = "en";

    /** Patient notice when staff hand the chat back to the bot (issue #26). */
    public static final String RETURN_TO_BOT_TEXT =
            "You're back with the booking assistant — type menu anytime.";

    private static final int MAX_PARAM_CHARS = 1024;

    private final String templateName;
    private final String language;

    public StaffReplyTemplate(
            @Value("${whatsapp.templates.staff-reply.name:handoff_staff_reply_v1}")
            String templateName,
            @Value("${whatsapp.templates.staff-reply.language:en}")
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

    /** Free-form staff reply, inside the patient's 24-hour window. */
    public OutMsg replyText(String staffText) {
        return MessageFactory.text(staffText);
    }

    /**
     * Approved-template staff reply, outside the 24-hour window. Body
     * parameters, in template order: {{1}} clinic name, {{2}} the staff
     * message (flattened to one line, truncated).
     */
    public OutMsg replyTemplate(String clinicName, String staffText) {
        return MessageFactory.template(templateName, language,
                List.of(param(clinicName), param(staffText)), List.of());
    }

    /** Free-form return-to-bot notice, inside the 24-hour window. */
    public OutMsg returnToBotText() {
        return MessageFactory.text(RETURN_TO_BOT_TEXT);
    }

    /** Template return-to-bot notice, outside the 24-hour window. */
    public OutMsg returnToBotTemplate(String clinicName) {
        return replyTemplate(clinicName, RETURN_TO_BOT_TEXT);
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
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
