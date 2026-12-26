package com.shivam.doctordesk.whatsapp.outbound;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SuppressWarnings("unchecked")
class DoctorUnavailableTemplateTests {

    private static final Clinic CLINIC =
            new Clinic(UUID.randomUUID(), "Test Clinic", "pnid-1", "+91 80", ZoneId.of("Asia/Kolkata"), 15);
    private static final UUID APPOINTMENT_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);
    private static final LocalTime START = LocalTime.of(10, 0);
    private static final LocalTime END = LocalTime.of(11, 0);

    private OutboundMessenger messenger;
    private DoctorUnavailableTemplate template;

    @BeforeEach
    void setUp() {
        messenger = mock(OutboundMessenger.class);
        template = new DoctorUnavailableTemplate(messenger, null, null);
    }

    private static Map<String, Object> templateOf(OutMsg msg) {
        return (Map<String, Object>) msg.content().get("template");
    }

    private static List<String> bodyParamTexts(OutMsg msg) {
        List<Map<String, Object>> components = (List<Map<String, Object>>) templateOf(msg).get("components");
        List<Map<String, Object>> parameters = (List<Map<String, Object>>) components.get(0).get("parameters");
        return parameters.stream().map(p -> (String) p.get("text")).toList();
    }

    private static List<String> buttonPayloads(OutMsg msg) {
        List<Map<String, Object>> components = (List<Map<String, Object>>) templateOf(msg).get("components");
        return components.stream()
                .filter(c -> "button".equals(c.get("type")))
                .map(c -> (String) ((List<Map<String, Object>>) c.get("parameters")).get(0).get("payload"))
                .toList();
    }

    @Test
    void defaultsToApprovedTemplateNameAndEnglish() {
        assertThat(template.templateName()).isEqualTo("doctor_unavailable_reschedule_v1");
        assertThat(template.language()).isEqualTo("en");

        DoctorUnavailableTemplate blankConfig = new DoctorUnavailableTemplate(messenger, "  ", "");
        assertThat(blankConfig.templateName()).isEqualTo("doctor_unavailable_reschedule_v1");
        assertThat(blankConfig.language()).isEqualTo("en");
    }

    @Test
    void configuredNameAndLanguageAreUsed() {
        DoctorUnavailableTemplate custom =
                new DoctorUnavailableTemplate(messenger, "doctor_unavailable_reschedule_v2", "hi");

        OutMsg msg = custom.message(APPOINTMENT_ID, "Test Clinic", "Dr Rao", DATE, START, END);

        assertThat(templateOf(msg))
                .containsEntry("name", "doctor_unavailable_reschedule_v2")
                .containsEntry("language", Map.of("code", "hi"));
    }

    @Test
    void messageHasGenericParamsAndPerAppointmentButtonPayloads() {
        OutMsg msg = template.message(APPOINTMENT_ID, "Test Clinic", "Dr Rao", DATE, START, END);

        assertThat(msg.messageType()).isEqualTo("TEMPLATE");
        assertThat(msg.appointmentId()).isEqualTo(APPOINTMENT_ID);
        assertThat(templateOf(msg))
                .containsEntry("name", "doctor_unavailable_reschedule_v1")
                .containsEntry("language", Map.of("code", "en"));
        assertThat(bodyParamTexts(msg)).containsExactly(
                "Test Clinic", "Dr Rao", "28 Dec 2026", "10:00 AM - 11:00 AM");
        assertThat(buttonPayloads(msg)).containsExactly(
                "resched_" + APPOINTMENT_ID, "cancelyes_" + APPOINTMENT_ID);
    }

    @Test
    void messageContainsNoInternalReasonOrPromotionalContent() {
        OutMsg msg = template.message(APPOINTMENT_ID, "Test Clinic", "Dr Rao", DATE, START, END);

        // Only clinic, doctor, date and window are parameters: there is no slot in
        // the payload where an internal reason (leave, illness, ...) could leak, and
        // nothing promotional that would push the template out of Utility.
        assertThat(bodyParamTexts(msg)).hasSize(4);
        String allParams = String.join(" ", bodyParamTexts(msg)).toLowerCase();
        assertThat(allParams)
                .doesNotContain("leave", "ill", "sick", "emergency", "family", "reason",
                        "offer", "discount", "% off", "free", "book now");
    }

    @Test
    void sendDelegatesToOutboundMessengerWithCallerIdempotencyKey() {
        template.send(CLINIC, "+919800000001", APPOINTMENT_ID, "Dr Rao", DATE, START, END,
                "unavailability:appt-1");

        ArgumentCaptor<OutMsg> captor = ArgumentCaptor.forClass(OutMsg.class);
        verify(messenger).send(eq(CLINIC), eq("+919800000001"), eq("unavailability:appt-1"), captor.capture());
        OutMsg msg = captor.getValue();
        assertThat(msg.messageType()).isEqualTo("TEMPLATE");
        assertThat(msg.appointmentId()).isEqualTo(APPOINTMENT_ID);
        assertThat(bodyParamTexts(msg)).containsExactly(
                "Test Clinic", "Dr Rao", "28 Dec 2026", "10:00 AM - 11:00 AM");
        assertThat(buttonPayloads(msg)).containsExactly(
                "resched_" + APPOINTMENT_ID, "cancelyes_" + APPOINTMENT_ID);
    }

    @Test
    void sendFromAppointmentViewUsesItsDoctorDateAndWindow() {
        AppointmentView appointment = new AppointmentView(APPOINTMENT_ID, "Dr Rao", DATE, START, END,
                1, null, AppointmentStatus.RESCHEDULE_REQUIRED);

        OutMsg built = template.message("Test Clinic", appointment);
        assertThat(bodyParamTexts(built)).containsExactly(
                "Test Clinic", "Dr Rao", "28 Dec 2026", "10:00 AM - 11:00 AM");

        template.send(CLINIC, "+919800000001", appointment, "unavailability:appt-1");

        ArgumentCaptor<OutMsg> captor = ArgumentCaptor.forClass(OutMsg.class);
        verify(messenger).send(eq(CLINIC), eq("+919800000001"), eq("unavailability:appt-1"), captor.capture());
        assertThat(captor.getValue().appointmentId()).isEqualTo(APPOINTMENT_ID);
        assertThat(buttonPayloads(captor.getValue())).containsExactly(
                "resched_" + APPOINTMENT_ID, "cancelyes_" + APPOINTMENT_ID);
    }

    @Test
    void blankIdempotencyKeyOrRecipientIsRejectedBeforeSending() {
        assertThatThrownBy(() -> template.send(CLINIC, "+919800000001", APPOINTMENT_ID,
                "Dr Rao", DATE, START, END, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idempotencyKey");
        assertThatThrownBy(() -> template.send(CLINIC, "", APPOINTMENT_ID,
                "Dr Rao", DATE, START, END, "key-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("toE164");
        AppointmentView appointment = new AppointmentView(APPOINTMENT_ID, "Dr Rao", DATE, START, END,
                1, null, AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThatThrownBy(() -> template.send(CLINIC, "+919800000001", appointment, null))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(messenger);
    }

    @Test
    void messageRejectsMissingAppointmentDetails() {
        assertThatThrownBy(() -> template.message(null, "Test Clinic", "Dr Rao", DATE, START, END))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> template.message(APPOINTMENT_ID, " ", "Dr Rao", DATE, START, END))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clinicName");
        assertThatThrownBy(() -> template.message(APPOINTMENT_ID, "Test Clinic", null, DATE, START, END))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("doctorName");
        assertThatThrownBy(() -> template.message(APPOINTMENT_ID, "Test Clinic", "Dr Rao", null, START, END))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> template.message(APPOINTMENT_ID, "Test Clinic", "Dr Rao", DATE, null, END))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> template.message(APPOINTMENT_ID, "Test Clinic", "Dr Rao", DATE, START, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> template.message("Test Clinic", null))
                .isInstanceOf(NullPointerException.class);
    }
}
