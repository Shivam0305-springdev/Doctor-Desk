package com.shivam.doctordesk.whatsapp.inbound;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.conversation.ConversationService;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;

/**
 * After the controller returns 200: parse the payload, find the clinic, run the state machine, and send replies in the background.
 * Status events (sent/delivered/read/failed) update t_outbound_messages.
 */
@Service
public class WebhookProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(WebhookProcessor.class);

    private final JsonSupport json;
    private final ClinicRepository clinics;
    private final ConversationService conversation;
    private final OutboundMessenger messenger;
    private final MessageLogRepository messageLog;

    public WebhookProcessor(JsonSupport json, ClinicRepository clinics, ConversationService conversation,
                            OutboundMessenger messenger, MessageLogRepository messageLog) {
        this.json = json;
        this.clinics = clinics;
        this.conversation = conversation;
        this.messenger = messenger;
        this.messageLog = messageLog;
    }

    @Async("webhookExecutor")
    public void processAsync(String rawBody) {
        try {
            process(rawBody);
        } catch (Exception e) {
            LOG.error("Webhook processing failed", e);
        }
    }

    void process(String rawBody) {
        WebhookPayload payload = json.fromJson(rawBody, WebhookPayload.class);
        if (payload == null || payload.entry() == null) {
            return;
        }
        for (WebhookPayload.Entry entry : payload.entry()) {
            if (entry == null || entry.changes() == null) {
                continue;
            }
            for (WebhookPayload.Change change : entry.changes()) {
                if (change == null || change.value() == null) {
                    continue;
                }
                if (change.field() != null && !"messages".equals(change.field())) {
                    continue;
                }
                handleValue(change.value());
            }
        }
    }

    private void handleValue(WebhookPayload.Value value) {
        String phoneNumberId = value.metadata() == null ? null : value.metadata().phoneNumberId();
        if (phoneNumberId == null) {
            return;
        }
        Optional<Clinic> clinic = clinics.findActiveByPhoneNumberId(phoneNumberId);
        if (clinic.isEmpty()) {
            LOG.warn("No active clinic for phone_number_id={}", phoneNumberId);
            return;
        }
        if (value.statuses() != null) {
            value.statuses().forEach(this::applyStatus);
        }
        if (value.messages() != null) {
            for (WebhookPayload.Message m : value.messages()) {
                handleMessage(clinic.get(), m, profileName(value, m));
            }
        }
    }

    private void handleMessage(Clinic clinic, WebhookPayload.Message raw, String profileName) {
        InboundMessage in = InboundMessage.from(raw, profileName);
        if (in == null) {
            LOG.warn("Inbound skipped: no sender phone/id (username-only user?)");
            return;
        }

        List<OutMsg> replies;
        try {
            replies = conversation.handle(clinic, in); // The DB transaction commits here
        } catch (Exception e) {
            LOG.error("Conversation failed wamid={}", in.wamid(), e);
            sendFallback(clinic, in);
            return;
        }

        for (int i = 0; i < replies.size(); i++) {
            try {
                messenger.send(clinic, in.fromPhone(), in.wamid() + ":" + i, replies.get(i));
            } catch (Exception e) {
                LOG.error("Send failed wamid={} idx={} to={}", in.wamid(), i, Phone.mask(in.fromPhone()), e);
            }
        }
    }

    private static String profileName(WebhookPayload.Value value, WebhookPayload.Message raw) {
        if (value.contacts() == null || raw == null) return null;
        return value.contacts().stream().filter(c -> c != null && c.profile() != null)
                .filter(c -> c.waId() == null || Phone.e164(c.waId()).equals(Phone.e164(raw.from())))
                .map(c -> c.profile().name()).findFirst().orElse(null);
    }

    private void sendFallback(Clinic clinic, InboundMessage in) {
        try {
            messenger.send(clinic, in.fromPhone(), in.wamid() + ":error", MessageFactory.text(
                    "We encountered a technical issue. Please try again shortly "
                            + "or contact the reception."));
        } catch (Exception e) {
            LOG.error("Fallback send failed wamid={}", in.wamid(), e);
        }
    }

    private void applyStatus(WebhookPayload.Status s) {
        if (s == null || s.id() == null || s.status() == null) {
            return;
        }
        String code = null;
        String message = null;
        if (s.errors() != null && !s.errors().isEmpty() && s.errors().get(0) != null) {
            WebhookPayload.ErrorItem err = s.errors().get(0);
            code = err.code() == null ? null : String.valueOf(err.code());
            message = err.title() != null ? err.title() : err.message();
        }
        messageLog.applyStatus(s.id(), s.status().toUpperCase(Locale.ROOT), code, message);
    }
}
