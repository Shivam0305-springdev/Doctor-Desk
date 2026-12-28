package com.shivam.doctordesk.whatsapp.outbound;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository;
import com.shivam.doctordesk.support.TestJson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OutboundMessengerUnitTests {

    private static final Clinic CLINIC =
            new Clinic(UUID.randomUUID(), "Test Clinic", "pnid-1", "+91 80", ZoneId.of("Asia/Kolkata"), 15);
    private static final String TO = "+919800000001";

    private WhatsAppClient client;
    private MessageLogRepository messageLog;
    private PortalDirectoryRepository directory;
    private JsonSupport json;
    private OutboundMessenger messenger;

    @BeforeEach
    void setUp() {
        client = mock(WhatsAppClient.class);
        messageLog = mock(MessageLogRepository.class);
        directory = mock(PortalDirectoryRepository.class);
        json = TestJson.support();
        messenger = new OutboundMessenger(client, messageLog, directory, json);
    }

    @Test
    void duplicateKeyIsNotSentAgain() {
        when(messageLog.insertOutboundPending(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        OutboundMessenger.SendOutcome outcome =
                messenger.send(CLINIC, TO, "wamid.A:0", MessageFactory.text("hi"));

        assertThat(outcome.outcome()).isEqualTo(OutboundMessenger.Outcome.ALREADY_RECORDED);
        assertThat(outcome.deliveredOrRecorded()).isTrue();
        verifyNoInteractions(client);
    }

    @Test
    @SuppressWarnings("unchecked")
    void successfulSendIsMarkedSent() {
        UUID rowId = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        OutMsg msg = MessageFactory.buttons("body", java.util.List.of(new MessageFactory.Btn("menu", "Menu")),
                appointmentId);
        when(messageLog.insertOutboundPending(any(), any(), any(), any(), any(), any())).thenReturn(Optional.of(rowId));
        when(client.send(eq("pnid-1"), anyString())).thenReturn(new WhatsAppClient.SendResult(true, "wamid.OUT", null, null));

        OutboundMessenger.SendOutcome outcome = messenger.send(CLINIC, TO, "wamid.A:0", msg);

        assertThat(outcome.outcome()).isEqualTo(OutboundMessenger.Outcome.SENT);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(messageLog).insertOutboundPending(eq(CLINIC.id()), eq(appointmentId), eq(TO), eq("INTERACTIVE"),
                eq("wamid.A:0"), payload.capture());
        verify(client).send("pnid-1", payload.getValue());
        verify(messageLog).markSent(rowId, "wamid.OUT");
        verify(messageLog, never()).markFailed(any(), any(), any());

        Map<String, Object> sent = json.fromJson(payload.getValue(), Map.class);
        assertThat(sent)
                .containsEntry("messaging_product", "whatsapp")
                .containsEntry("recipient_type", "individual")
                .containsEntry("to", "919800000001")
                .containsEntry("type", "interactive")
                .containsKey("interactive");
    }

    @Test
    void failedSendIsMarkedFailed() {
        UUID rowId = UUID.randomUUID();
        when(messageLog.insertOutboundPending(any(), any(), any(), any(), any(), any())).thenReturn(Optional.of(rowId));
        when(client.send(any(), any())).thenReturn(new WhatsAppClient.SendResult(false, null, "190", "Token expired"));

        OutboundMessenger.SendOutcome outcome =
                messenger.send(CLINIC, TO, "wamid.A:0", MessageFactory.text("hi"));

        assertThat(outcome.outcome()).isEqualTo(OutboundMessenger.Outcome.FAILED);
        assertThat(outcome.errorCode()).isEqualTo("190");
        assertThat(outcome.errorMessage()).isEqualTo("Token expired");
        assertThat(outcome.deliveredOrRecorded()).isFalse();
        verify(messageLog).markFailed(rowId, "190", "Token expired");
        verify(messageLog, never()).markSent(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void templateSendGoesThroughSamePendingAndSentBookkeeping() {
        UUID rowId = UUID.randomUUID();
        UUID appointmentId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        DoctorUnavailableTemplate template = new DoctorUnavailableTemplate(messenger, null, null);
        when(messageLog.insertOutboundPending(any(), any(), any(), any(), any(), any())).thenReturn(Optional.of(rowId));
        when(client.send(eq("pnid-1"), anyString()))
                .thenReturn(new WhatsAppClient.SendResult(true, "wamid.TPL", null, null));

        template.send(CLINIC, TO, appointmentId, "Dr Rao",
                LocalDate.of(2026, 12, 28), LocalTime.of(10, 0), LocalTime.of(11, 0),
                "unavailability:appt-1");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(messageLog).insertOutboundPending(eq(CLINIC.id()), eq(appointmentId), eq(TO), eq("TEMPLATE"),
                eq("unavailability:appt-1"), payload.capture());
        verify(client).send("pnid-1", payload.getValue());
        verify(messageLog).markSent(rowId, "wamid.TPL");

        Map<String, Object> sent = json.fromJson(payload.getValue(), Map.class);
        assertThat(sent)
                .containsEntry("messaging_product", "whatsapp")
                .containsEntry("recipient_type", "individual")
                .containsEntry("to", "919800000001")
                .containsEntry("type", "template");
        Map<String, Object> templateJson = (Map<String, Object>) sent.get("template");
        assertThat(templateJson)
                .containsEntry("name", "doctor_unavailable_reschedule_v1")
                .containsEntry("language", Map.of("code", "en"));
        assertThat(payload.getValue())
                .contains("resched_" + appointmentId)
                .contains("cancelyes_" + appointmentId)
                .contains("Test Clinic")
                .contains("Dr Rao");
    }

    @Test
    void optedOutPatientIsBlockedBeforeAnyRowOrMetaCall() {
        when(directory.isOptedOut(CLINIC.id(), TO)).thenReturn(true);

        OutboundMessenger.SendOutcome outcome =
                messenger.send(CLINIC, TO, "reminder:1", MessageFactory.text("reminder"));

        assertThat(outcome.outcome()).isEqualTo(OutboundMessenger.Outcome.FAILED);
        assertThat(outcome.errorCode()).isEqualTo(OutboundMessenger.OPTED_OUT_ERROR_CODE);
        assertThat(outcome.blockedByOptOut()).isTrue();
        assertThat(outcome.deliveredOrRecorded()).isFalse();
        verifyNoInteractions(client);
        verifyNoInteractions(messageLog);
    }

    @Test
    void optOutExemptAndStaffSendsStillGoOut() {
        when(directory.isOptedOut(CLINIC.id(), TO)).thenReturn(true);
        when(messageLog.insertOutboundPending(any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(UUID.randomUUID()));
        when(client.send(any(), any()))
                .thenReturn(new WhatsAppClient.SendResult(true, "wamid.OUT", null, null));

        // STOP confirmation / emergency safety reply.
        assertThat(messenger.send(CLINIC, TO, "stop:confirm",
                MessageFactory.textExemptFromOptOut("unsubscribed")).outcome())
                .isEqualTo(OutboundMessenger.Outcome.SENT);
        // Staff alert to a number that is also an opted-out patient.
        assertThat(messenger.sendToStaff(CLINIC, TO, "handoff:alert",
                MessageFactory.text("patient waiting")).outcome())
                .isEqualTo(OutboundMessenger.Outcome.SENT);
    }
}
