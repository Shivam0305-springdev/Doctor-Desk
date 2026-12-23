package com.shivam.doctordesk.whatsapp.inbound;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;
import com.shivam.doctordesk.whatsapp.inbound.WebhookPayload.Button;
import com.shivam.doctordesk.whatsapp.inbound.WebhookPayload.Interactive;
import com.shivam.doctordesk.whatsapp.inbound.WebhookPayload.Message;
import com.shivam.doctordesk.whatsapp.inbound.WebhookPayload.Reply;
import com.shivam.doctordesk.whatsapp.inbound.WebhookPayload.Text;

import static org.assertj.core.api.Assertions.assertThat;

class InboundMessageUnitTests {

    private static final String FROM = "919800000001";
    private static final String E164 = "+919800000001";

    private static Message message(String type, Text text, Interactive interactive, Button button) {
        return new Message(FROM, "wamid-1", type, text, interactive, button);
    }

    @Test
    void returnsNullWithoutSenderOrId() {
        assertThat(InboundMessage.from(null)).isNull();
        assertThat(InboundMessage.from(new Message(FROM, null, "text", new Text("hi"), null, null))).isNull();
        assertThat(InboundMessage.from(new Message(null, "wamid-1", "text", new Text("hi"), null, null))).isNull();
        assertThat(InboundMessage.from(new Message(" ", "wamid-1", "text", new Text("hi"), null, null))).isNull();
    }

    @Test
    void mapsTextMessage() {
        assertThat(InboundMessage.from(message("text", new Text("Hello"), null, null)))
                .isEqualTo(new InboundMessage("wamid-1", E164, Kind.TEXT, "Hello", null, "TEXT"));
    }

    @Test
    void textWithoutBodyIsUnsupported() {
        assertThat(InboundMessage.from(message("text", null, null, null)).kind()).isEqualTo(Kind.UNSUPPORTED);
    }

    @Test
    void mapsButtonReply() {
        Interactive interactive = new Interactive("button_reply", new Reply("book", "Book appointment"), null);

        assertThat(InboundMessage.from(message("interactive", null, interactive, null)))
                .isEqualTo(new InboundMessage("wamid-1", E164, Kind.REPLY, "Book appointment", "book", "INTERACTIVE"));
    }

    @Test
    void mapsListReply() {
        Interactive interactive = new Interactive("list_reply", null, new Reply("doc_1", "Dr A"));

        InboundMessage in = InboundMessage.from(message("interactive", null, interactive, null));

        assertThat(in.kind()).isEqualTo(Kind.REPLY);
        assertThat(in.replyId()).isEqualTo("doc_1");
        assertThat(in.text()).isEqualTo("Dr A");
    }

    @Test
    void interactiveWithoutReplyIsUnsupported() {
        assertThat(InboundMessage.from(message("interactive", null, null, null)).kind()).isEqualTo(Kind.UNSUPPORTED);
        assertThat(InboundMessage.from(message("interactive", null, new Interactive("nfm_reply", null, null), null))
                .msgType()).isEqualTo("INTERACTIVE");
    }

    @Test
    void mapsTemplateQuickReplyButton() {
        assertThat(InboundMessage.from(message("button", null, null, new Button("book", "Book now"))))
                .isEqualTo(new InboundMessage("wamid-1", E164, Kind.REPLY, "Book now", "book", "BUTTON"));
        assertThat(InboundMessage.from(message("button", null, null, null)).kind()).isEqualTo(Kind.UNSUPPORTED);
    }

    @Test
    void otherTypesAreUnsupportedWithUppercaseType() {
        assertThat(InboundMessage.from(message("image", null, null, null)))
                .isEqualTo(new InboundMessage("wamid-1", E164, Kind.UNSUPPORTED, null, null, "IMAGE"));
        assertThat(InboundMessage.from(message(null, null, null, null)).msgType()).isEqualTo("UNKNOWN");
    }
}
