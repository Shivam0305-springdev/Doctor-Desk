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
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository;

/**
 * Send flow: PENDING row (idempotent) -> Meta API call -> SENT (wamid) or FAILED.
 *
 * <p>Repeating a send with the same idempotency key never messages the
 * patient twice: a key whose row is PENDING/SENT/DELIVERED/READ is skipped
 * ({@link Outcome#ALREADY_RECORDED}). A key whose previous attempt FAILED is
 * reclaimed and sent again, which is what makes outbox dispatch retries
 * (issue #16) actually reach Meta instead of being swallowed by the
 * idempotency check.
 *
 * <p><b>Opt-out gate (issue #38).</b> {@link #send} is patient-bound: when
 * the recipient has opted out (texted STOP, or staff toggled it in the
 * portal) the send is blocked before any outbound row or Meta call and
 * answers {@code FAILED} with error code {@link #OPTED_OUT_ERROR_CODE},
 * so reminders, unavailability notices, portal notifications, staff
 * replies and bot replies all honour STOP — including a STOP recorded
 * after a notice was queued. Only messages explicitly marked
 * {@link OutMsg#optOutExempt()} (the STOP confirmation, the emergency
 * safety reply) still go out. Staff-bound sends (handoff alerts to the
 * clinic's staff number, password resets) use {@link #sendToStaff} and
 * never consult the patient flag, so a staff member who is also a
 * patient of the clinic still gets their alerts.
 */
@Component
public class OutboundMessenger {

    private static final Logger LOG = LoggerFactory.getLogger(OutboundMessenger.class);

    /** Error code for a send blocked by the patient opt-out gate. */
    public static final String OPTED_OUT_ERROR_CODE = "PATIENT_OPTED_OUT";

    /** What one send call did, for callers that persist delivery outcomes (the outbox). */
    public enum Outcome {
        /** Meta accepted the message in this call. */
        SENT,
        /** Meta rejected the message (or was unreachable); error code/message are set. */
        FAILED,
        /** The idempotency key already had a non-failed row; nothing was sent again. */
        ALREADY_RECORDED
    }

    public record SendOutcome(Outcome outcome, String errorCode, String errorMessage) {

        public static SendOutcome sent() {
            return new SendOutcome(Outcome.SENT, null, null);
        }

        public static SendOutcome alreadyRecorded() {
            return new SendOutcome(Outcome.ALREADY_RECORDED, null, null);
        }

        public static SendOutcome failed(String errorCode, String errorMessage) {
            return new SendOutcome(Outcome.FAILED, errorCode, errorMessage);
        }

        /** True when the patient has (or is already getting) this message; no retry needed. */
        public boolean deliveredOrRecorded() {
            return outcome != Outcome.FAILED;
        }

        /** True when the opt-out gate blocked this send; retrying will not help. */
        public boolean blockedByOptOut() {
            return OPTED_OUT_ERROR_CODE.equals(errorCode);
        }
    }

    private final WhatsAppClient client;
    private final MessageLogRepository messageLog;
    private final PortalDirectoryRepository directory;
    private final JsonSupport json;

    public OutboundMessenger(WhatsAppClient client, MessageLogRepository messageLog,
                             PortalDirectoryRepository directory, JsonSupport json) {
        this.client = client;
        this.messageLog = messageLog;
        this.directory = directory;
        this.json = json;
    }

    /** Patient-bound send: blocked when the patient has opted out (STOP). */
    public SendOutcome send(Clinic clinic, String toE164, String idempotencyKey, OutMsg msg) {
        if (!msg.optOutExempt() && directory.isOptedOut(clinic.id(), toE164)) {
            LOG.info("Outbound blocked: patient opted out clinic={} to={} key={}",
                    clinic.name(), Phone.mask(toE164), idempotencyKey);
            return SendOutcome.failed(OPTED_OUT_ERROR_CODE,
                    "Patient opted out of WhatsApp messages; follow up manually");
        }
        return sendInternal(clinic, toE164, idempotencyKey, msg);
    }

    /**
     * Staff-bound send (handoff alert, password reset): the recipient is
     * clinic staff, not a patient, so the patient opt-out flag does not
     * apply even when the same number is also a patient of the clinic.
     */
    public SendOutcome sendToStaff(Clinic clinic, String toE164, String idempotencyKey,
                                   OutMsg msg) {
        return sendInternal(clinic, toE164, idempotencyKey, msg);
    }

    private SendOutcome sendInternal(Clinic clinic, String toE164, String idempotencyKey,
                                     OutMsg msg) {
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
            return SendOutcome.alreadyRecorded();
        }

        WhatsAppClient.SendResult result = client.send(clinic.phoneNumberId(), payloadJson);
        if (result.ok()) {
            messageLog.markSent(rowId.get(), result.wamid());
            return SendOutcome.sent();
        }
        messageLog.markFailed(rowId.get(), result.errorCode(), result.errorMessage());
        LOG.warn("Outbound failed clinic={} to={} code={}", clinic.name(), Phone.mask(toE164), result.errorCode());
        return SendOutcome.failed(result.errorCode(), result.errorMessage());
    }
}
