package com.shivam.doctordesk.whatsapp.outbound;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.common.Fmt;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;

/**
 * Sends the approved doctor-unavailability Utility template (issue #23) through the
 * normal {@link OutboundMessenger} path, so template sends get the same PENDING row,
 * idempotency key and SENT/FAILED bookkeeping as every other outbound message.
 *
 * <p>The template must exist and be approved in Meta before any send can succeed;
 * see {@code docs/WHATSAPP_TEMPLATES.md} for the exact name, language, body text,
 * variables and quick-reply buttons to create. The approved body is generic: it
 * carries only the clinic name, doctor name, appointment date and time window.
 * The internal unavailability reason is never a parameter, and there is no
 * promotional content, so the message stays in the Utility category.
 *
 * <p>Button order is part of the contract with the approved template: index 0 is
 * "Reschedule" with payload {@code resched_<appointmentId>}, index 1 is
 * "Cancel appointment" with payload {@code cancelyes_<appointmentId>}. The cancel
 * payload reuses the id the conversation flow already handles; the reschedule
 * payload is consumed by the reschedule flow (a later issue).
 *
 * <p>Who decides to send (confirmed unavailability, outbox dispatch) is issue #16;
 * this component only builds and sends one template message for one appointment,
 * with the caller's idempotency key.
 */
@Component
public class DoctorUnavailableTemplate {

    public static final String DEFAULT_NAME = "doctor_unavailable_reschedule_v1";
    public static final String DEFAULT_LANGUAGE = "en";
    public static final String RESCHEDULE_PAYLOAD_PREFIX = "resched_";
    public static final String CANCEL_PAYLOAD_PREFIX = "cancelyes_";

    private final OutboundMessenger messenger;
    private final String templateName;
    private final String language;

    public DoctorUnavailableTemplate(OutboundMessenger messenger,
                                     @Value("${whatsapp.templates.doctor-unavailable.name:doctor_unavailable_reschedule_v1}")
                                     String templateName,
                                     @Value("${whatsapp.templates.doctor-unavailable.language:en}")
                                     String language) {
        this.messenger = messenger;
        this.templateName = blankToDefault(templateName, DEFAULT_NAME);
        this.language = blankToDefault(language, DEFAULT_LANGUAGE);
    }

    public String templateName() {
        return templateName;
    }

    public String language() {
        return language;
    }

    /**
     * Builds the template message for one affected appointment. Body parameters, in
     * template order: {{1}} clinic name, {{2}} doctor name, {{3}} appointment date,
     * {{4}} appointment time window.
     */
    public OutMsg message(UUID appointmentId, String clinicName, String doctorName,
                          LocalDate date, LocalTime start, LocalTime end) {
        Objects.requireNonNull(appointmentId, "appointmentId");
        requireText(clinicName, "clinicName");
        requireText(doctorName, "doctorName");
        Objects.requireNonNull(date, "date");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        return MessageFactory.template(templateName, language,
                List.of(clinicName.trim(), doctorName.trim(),
                        date.format(Fmt.DATE), Fmt.window(start, end)),
                List.of(RESCHEDULE_PAYLOAD_PREFIX + appointmentId,
                        CANCEL_PAYLOAD_PREFIX + appointmentId),
                appointmentId);
    }

    /** Convenience overload for callers holding an {@link AppointmentView}. */
    public OutMsg message(String clinicName, AppointmentView appointment) {
        Objects.requireNonNull(appointment, "appointment");
        return message(appointment.id(), clinicName, appointment.doctorName(),
                appointment.date(), appointment.start(), appointment.end());
    }

    /**
     * Sends the template to one patient. {@code idempotencyKey} is owned by the
     * caller (the outbox in issue #16) and makes a repeat call a no-op in
     * {@link OutboundMessenger} instead of a duplicate patient message.
     */
    public OutboundMessenger.SendOutcome send(Clinic clinic, String toE164, UUID appointmentId,
                                              String doctorName, LocalDate date, LocalTime start,
                                              LocalTime end, String idempotencyKey) {
        Objects.requireNonNull(clinic, "clinic");
        requireText(toE164, "toE164");
        requireText(idempotencyKey, "idempotencyKey");
        return messenger.send(clinic, toE164, idempotencyKey,
                message(appointmentId, clinic.name(), doctorName, date, start, end));
    }

    /** Convenience overload for callers holding an {@link AppointmentView}. */
    public OutboundMessenger.SendOutcome send(Clinic clinic, String toE164,
                                              AppointmentView appointment, String idempotencyKey) {
        Objects.requireNonNull(clinic, "clinic");
        requireText(toE164, "toE164");
        requireText(idempotencyKey, "idempotencyKey");
        return messenger.send(clinic, toE164, idempotencyKey, message(clinic.name(), appointment));
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static void requireText(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(what + " must not be blank");
        }
    }
}
