package com.shivam.doctordesk.whatsapp.inbound;

import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.shivam.doctordesk.conversation.ConversationService;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.support.TestJson;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WebhookProcessorUnitTests {

    private static final Clinic CLINIC =
            new Clinic(UUID.randomUUID(), "Test Clinic", "pnid-1", "+91 80", ZoneId.of("Asia/Kolkata"), 15);

    private ClinicRepository clinics;
    private ConversationService conversation;
    private OutboundMessenger messenger;
    private MessageLogRepository messageLog;
    private WebhookProcessor processor;

    @BeforeEach
    void setUp() {
        clinics = mock(ClinicRepository.class);
        conversation = mock(ConversationService.class);
        messenger = mock(OutboundMessenger.class);
        messageLog = mock(MessageLogRepository.class);
        processor = new WebhookProcessor(TestJson.support(), clinics, conversation, messenger, messageLog);
        when(clinics.findActiveByPhoneNumberId("pnid-1")).thenReturn(Optional.of(CLINIC));
    }

    private static String payload(String field, String phoneNumberId, String valueBody) {
        return """
                {"object":"whatsapp_business_account","entry":[{"id":"waba","changes":[{"field":"%s","value":{
                  "messaging_product":"whatsapp",
                  "metadata":{"display_phone_number":"918000000000","phone_number_id":"%s"},
                  %s
                }}]}]}""".formatted(field, phoneNumberId, valueBody);
    }

    private static String textMessage(String from, String body) {
        return """
                "contacts":[{"profile":{"name":"Test"},"wa_id":"%1$s"}],
                "messages":[{"from":"%1$s","id":"wamid.A","timestamp":"1","type":"text","text":{"body":"%2$s"}}]
                """.formatted(from, body);
    }

    @Test
    void textMessageIsHandledAndRepliesSentWithIndexedKeys() {
        OutMsg first = MessageFactory.text("one");
        OutMsg second = MessageFactory.text("two");
        when(conversation.handle(eq(CLINIC), any())).thenReturn(List.of(first, second));

        processor.process(payload("messages", "pnid-1", textMessage("919800000001", "hi")));

        ArgumentCaptor<InboundMessage> in = ArgumentCaptor.forClass(InboundMessage.class);
        verify(conversation).handle(eq(CLINIC), in.capture());
        assertThat(in.getValue()).isEqualTo(
                new InboundMessage("wamid.A", "+919800000001", Kind.TEXT, "hi", null, "TEXT", "Test"));
        verify(messenger).send(CLINIC, "+919800000001", "wamid.A:0", first);
        verify(messenger).send(CLINIC, "+919800000001", "wamid.A:1", second);
    }

    @Test
    void oneFailedSendDoesNotStopTheNext() {
        OutMsg first = MessageFactory.text("one");
        OutMsg second = MessageFactory.text("two");
        when(conversation.handle(eq(CLINIC), any())).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("boom")).when(messenger).send(any(), any(), eq("wamid.A:0"), any());

        processor.process(payload("messages", "pnid-1", textMessage("919800000001", "hi")));

        verify(messenger).send(CLINIC, "+919800000001", "wamid.A:1", second);
    }

    @Test
    void conversationFailureSendsFallbackMessage() {
        when(conversation.handle(any(), any())).thenThrow(new IllegalStateException("db down"));

        processor.process(payload("messages", "pnid-1", textMessage("919800000001", "hi")));

        verify(messenger).send(eq(CLINIC), eq("+919800000001"), eq("wamid.A:error"), any(OutMsg.class));
    }

    @Test
    void fallbackSendFailureIsSwallowed() {
        when(conversation.handle(any(), any())).thenThrow(new IllegalStateException("db down"));
        doThrow(new IllegalStateException("send down")).when(messenger).send(any(), any(), any(), any());

        assertThatCode(() -> processor.process(payload("messages", "pnid-1", textMessage("919800000001", "hi"))))
                .doesNotThrowAnyException();
    }

    @Test
    void messageWithoutSenderIsSkipped() {
        processor.process(payload("messages", "pnid-1",
                "\"messages\":[{\"id\":\"wamid.A\",\"type\":\"text\",\"text\":{\"body\":\"hi\"}}]"));

        verifyNoInteractions(conversation, messenger);
    }

    @Test
    void nonMessageFieldsAreIgnored() {
        processor.process(payload("account_update", "pnid-1", textMessage("919800000001", "hi")));

        verifyNoInteractions(clinics, conversation, messenger);
    }

    @Test
    void unknownClinicIsIgnored() {
        when(clinics.findActiveByPhoneNumberId("pnid-unknown")).thenReturn(Optional.empty());

        processor.process(payload("messages", "pnid-unknown", textMessage("919800000001", "hi")));

        verifyNoInteractions(conversation, messenger, messageLog);
    }

    @Test
    void missingMetadataIsIgnored() {
        processor.process("{\"entry\":[{\"changes\":[{\"field\":\"messages\",\"value\":{\"messages\":[]}}]}]}");

        verifyNoInteractions(clinics);
    }

    @Test
    void emptyOrPartialPayloadsAreIgnored() {
        processor.process("{}");
        processor.process("{\"entry\":[null,{\"changes\":null},{\"changes\":[null,{\"field\":\"messages\"}]}]}");

        verifyNoInteractions(clinics, conversation, messenger, messageLog);
    }

    @Test
    void statusesUpdateMessageLog() {
        processor.process(payload("messages", "pnid-1", """
                "statuses":[
                  {"id":"wamid.S1","status":"delivered","timestamp":"1","recipient_id":"919800000001"},
                  {"id":"wamid.S2","status":"failed","errors":[{"code":131047,"title":"Re-engagement message"}]},
                  {"id":"wamid.S3","status":"failed","errors":[{"message":"Only message"}]},
                  {"id":null,"status":"read"}
                ]"""));

        verify(messageLog).applyStatus("wamid.S1", "DELIVERED", null, null);
        verify(messageLog).applyStatus("wamid.S2", "FAILED", "131047", "Re-engagement message");
        verify(messageLog).applyStatus("wamid.S3", "FAILED", null, "Only message");
        verify(messageLog, never()).applyStatus(eq(null), anyString(), any(), any());
        verifyNoInteractions(conversation);
    }

    @Test
    void processAsyncSwallowsInvalidJson() {
        assertThatCode(() -> processor.processAsync("not json")).doesNotThrowAnyException();

        verifyNoInteractions(clinics, conversation, messenger, messageLog);
    }
}
