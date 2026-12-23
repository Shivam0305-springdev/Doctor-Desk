package com.shivam.doctordesk.whatsapp.outbound;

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
    private JsonSupport json;
    private OutboundMessenger messenger;

    @BeforeEach
    void setUp() {
        client = mock(WhatsAppClient.class);
        messageLog = mock(MessageLogRepository.class);
        json = TestJson.support();
        messenger = new OutboundMessenger(client, messageLog, json);
    }

    @Test
    void duplicateKeyIsNotSentAgain() {
        when(messageLog.insertOutboundPending(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        messenger.send(CLINIC, TO, "wamid.A:0", MessageFactory.text("hi"));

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

        messenger.send(CLINIC, TO, "wamid.A:0", msg);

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

        messenger.send(CLINIC, TO, "wamid.A:0", MessageFactory.text("hi"));

        verify(messageLog).markFailed(rowId, "190", "Token expired");
        verify(messageLog, never()).markSent(any(), any());
    }
}
