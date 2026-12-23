package com.shivam.doctordesk.whatsapp.outbound;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;

/**
 * Send flow: PENDING row (idempotent) -> Meta API call -> SENT (wamid) or FAILED.
 */
@Component
public class OutboundMessenger {

    private static final Logger LOG = LoggerFactory.getLogger(OutboundMessenger.class);

    private final WhatsAppClient client;
    private final MessageLogRepository messageLog;
    private final JsonSupport json;

    public OutboundMessenger(WhatsAppClient client, MessageLogRepository messageLog, JsonSupport json) {
        this.client = client;
        this.messageLog = messageLog;
        this.json = json;
    }

    public void send(Clinic clinic, String toE164, String idempotencyKey, OutMsg msg) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("recipient_type", "individual");
        body.put("to", Phone.digits(toE164));
        body.putAll(msg.content());
        String payloadJson = json.toJson(body);

        Optional<UUID> rowId = messageLog.insertOutboundPending(
                clinic.id(), msg.appointmentId(), toE164, msg.messageType(), idempotencyKey, payloadJson);
        if (rowId.isEmpty()) {
            LOG.info("Outbound already exists, skipping key={}", idempotencyKey);
            return;
        }

        WhatsAppClient.SendResult result = client.send(clinic.phoneNumberId(), payloadJson);
        if (result.ok()) {
            messageLog.markSent(rowId.get(), result.wamid());
        } else {
            messageLog.markFailed(rowId.get(), result.errorCode(), result.errorMessage());
            LOG.warn("Outbound failed clinic={} to={} code={}", clinic.name(), Phone.mask(toE164), result.errorCode());
        }
    }
}
