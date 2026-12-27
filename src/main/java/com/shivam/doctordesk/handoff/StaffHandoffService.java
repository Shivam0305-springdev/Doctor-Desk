package com.shivam.doctordesk.handoff;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.conversation.State;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.QueueEntry;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository.OutboundRecord;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.LockedSession;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;
import com.shivam.doctordesk.whatsapp.outbound.StaffReplyTemplate;

/**
 * Staff operation of human handoff (issue #26): the queue of patients
 * waiting in {@code HUMAN_HANDOFF}, staff takeover, staff reply from the
 * clinic WhatsApp number, and return-to-bot. Builds on the episodes and
 * staff alerts of issue #25; the patient-initiated {@code menu} exit and
 * the 12-hour timeout are unchanged.
 *
 * <p><b>Concurrency.</b> Every staff action first locks the session row
 * ({@code FOR UPDATE}) in a short transaction — the same lock the
 * conversation flow takes per patient message — so a staff return-to-bot
 * racing a patient message serialises: if the patient message wins it is
 * recorded during handoff (bot silent) and the return then hands back to
 * the bot; if the return wins, the patient message is processed in
 * {@code IDLE} and booking resumes. The return transition itself is also
 * version- and state-conditional, so exactly one return (and one patient
 * notice) ever happens. The WhatsApp send itself happens after the
 * locking transaction commits, so Meta latency never holds the session
 * lock, exactly like the webhook reply path.
 *
 * <p><b>Idempotency and audit.</b> Reply and return accept a client
 * {@code Idempotency-Key} (generated and returned when absent). The audit
 * row ({@code t_handoff_staff_actions}, V13) is inserted {@code PENDING}
 * before the send and completed {@code SENT}/{@code FAILED} with the
 * outbound row link; the derived outbound key
 * ({@code staff-reply:<sessionId>:<key>} /
 * {@code return-to-bot:<sessionId>:<key>}) goes through the existing
 * idempotent {@link OutboundMessenger}, so a retried request never
 * messages the patient twice, and a {@code FAILED} reply can be retried
 * with the same key. Takeover (explicit, or implicit when a staff reply
 * first acknowledges an open episode) and return are audited with actor
 * and timestamp; there are no silent state changes.
 *
 * <p><b>24-hour window.</b> A free-form text is sent only while the
 * patient messaged the clinic within the last 24 hours (checked against
 * the inbound log, never assumed); outside it the approved Utility
 * template is used (see {@link StaffReplyTemplate}).
 *
 * <p><b>Auth (pilot).</b> Callers are behind the shared admin API key and
 * must name themselves in {@code X-Admin-Actor} for the audit trail; that
 * actor is self-asserted until proper per-user clinic auth lands
 * (issue #33), which must bind the actor to an authenticated identity
 * before multi-tenant use. Logs mask the patient phone and never carry
 * the staff message text.
 */
@Service
public class StaffHandoffService {

    private static final Logger LOG = LoggerFactory.getLogger(StaffHandoffService.class);

    /** Largest queue page returned in one call. */
    public static final int MAX_QUEUE_LIMIT = 500;

    /** A PENDING audit row older than this may be reclaimed for a retry. */
    static final Duration STALE_PENDING = Duration.ofMinutes(10);

    private static final Duration CUSTOMER_SERVICE_WINDOW = Duration.ofHours(24);
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,100}");
    private static final int MAX_REPLY_CHARS = 4096;

    /** One queue row plus the patient's 24-hour window state. */
    public record QueueItem(QueueEntry entry, boolean windowOpen, Instant windowExpiresAt) {
    }

    /** Takeover outcome; {@code item} is null when the session already left the queue. */
    public record TakeoverResult(QueueItem item, StaffAction audit, String sessionState,
                                 boolean replayed) {
    }

    /** Staff-reply outcome; {@code deliveryStatus} mirrors the outbound row. */
    public record ReplyResult(StaffAction audit, String deliveryStatus, String wamid,
                              String messageKind, boolean windowOpen, boolean replayed) {
    }

    /** Return-to-bot outcome; the session is {@code IDLE} even if the notice failed. */
    public record ReturnResult(StaffAction audit, String sessionState, String deliveryStatus,
                               String wamid, String messageKind, boolean windowOpen,
                               boolean replayed) {
    }

    /** A send prepared inside the locking transaction, executed after commit. */
    private record Prepared(UUID auditId, String patientPhone, String outboundKey,
                            boolean windowOpen, String messageText) {
    }

    private final HandoffRepository handoffs;
    private final SessionRepository sessions;
    private final MessageLogRepository messageLog;
    private final OutboundMessenger messenger;
    private final StaffReplyTemplate templates;
    private final Clock clock;
    private final TransactionTemplate tx;

    public StaffHandoffService(HandoffRepository handoffs, SessionRepository sessions,
                               MessageLogRepository messageLog, OutboundMessenger messenger,
                               StaffReplyTemplate templates, Clock clock,
                               PlatformTransactionManager transactionManager) {
        this.handoffs = Objects.requireNonNull(handoffs, "handoffs");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.messageLog = Objects.requireNonNull(messageLog, "messageLog");
        this.messenger = Objects.requireNonNull(messenger, "messenger");
        this.templates = Objects.requireNonNull(templates, "templates");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tx = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    // ------------------------------------------------------------ queue

    /** Sessions in HUMAN_HANDOFF for the clinic, oldest waiting first. */
    public List<QueueItem> queue(UUID clinicId, int limit) {
        if (limit < 1 || limit > MAX_QUEUE_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_QUEUE_LIMIT);
        }
        Instant now = clock.instant();
        return handoffs.queue(clinicId, limit).stream()
                .map(entry -> queueItem(entry, now))
                .toList();
    }

    /** Chronological audit trail for one session; 404 for an unknown session. */
    public List<StaffAction> auditTrail(UUID clinicId, UUID sessionId) {
        sessions.findState(clinicId, sessionId)
                .orElseThrow(() -> notFound(sessionId));
        return handoffs.staffActionsForSession(clinicId, sessionId);
    }

    // ------------------------------------------------------------ takeover

    /**
     * Staff claims the chat: acknowledges the live episode (stopping
     * escalation, recording the latest taker for shift handover) and
     * audits the takeover. Replaying the same Idempotency-Key returns the
     * original audit row without a second takeover.
     */
    public TakeoverResult takeover(Clinic clinic, UUID sessionId, String actor,
                                   String idempotencyKey) {
        String checkedActor = requireActor(actor);
        String key = keyOrGenerate(idempotencyKey);
        return tx.execute(status -> {
            LockedSession session = lockSession(clinic.id(), sessionId);
            Optional<StaffAction> existing = handoffs.findStaffAction(
                    clinic.id(), sessionId, StaffActionKind.TAKEOVER, key);
            if (existing.isPresent()) {
                return new TakeoverResult(queueItemOrNull(clinic.id(), sessionId),
                        existing.get(), session.state(), true);
            }
            requireHandoff(session);
            Instant now = clock.instant();
            Optional<Episode> episode = handoffs.findLiveEpisode(clinic.id(), session.patientPhone());
            UUID auditId = UUID.randomUUID();
            handoffs.insertStaffAction(auditId, clinic.id(), sessionId,
                    episode.map(Episode::id).orElse(null), session.patientPhone(),
                    StaffActionKind.TAKEOVER, checkedActor, key, null,
                    StaffActionStatus.RECORDED, null, now);
            episode.ifPresent(e -> handoffs.markTakenOver(e.id(), checkedActor, now));
            LOG.info("HANDOFF takeover clinic={} session={} episode={} patient={}",
                    clinic.name(), sessionId, episode.map(Episode::id).orElse(null),
                    Phone.mask(session.patientPhone()));
            return new TakeoverResult(queueItemOrNull(clinic.id(), sessionId),
                    handoffs.findStaffActionById(auditId).orElseThrow(),
                    session.state(), false);
        });
    }

    // ------------------------------------------------------------ staff reply

    /**
     * Sends a staff reply to the patient from the clinic number. The
     * session must still be in HUMAN_HANDOFF (a replay of an already-sent
     * key returns the original outcome even after return-to-bot). A first
     * reply to an unacknowledged episode implicitly takes it over.
     */
    public ReplyResult reply(Clinic clinic, UUID sessionId, String actor, String text,
                             String idempotencyKey) {
        String checkedActor = requireActor(actor);
        String checkedText = requireReplyText(text);
        String key = keyOrGenerate(idempotencyKey);
        String outboundKey = "staff-reply:" + sessionId + ":" + key;

        Object preparedOrReplay = tx.execute(status -> {
            LockedSession session = lockSession(clinic.id(), sessionId);
            Instant now = clock.instant();
            Optional<StaffAction> existing = handoffs.findStaffAction(
                    clinic.id(), sessionId, StaffActionKind.STAFF_REPLY, key);
            if (existing.isPresent()) {
                StaffAction audit = existing.get();
                if (!checkedText.equals(audit.messageText())) {
                    throw new IllegalStateException(
                            "Idempotency-Key was already used for a different staff reply");
                }
                if (audit.status() == StaffActionStatus.SENT) {
                    return replyResult(clinic.id(), audit, true);
                }
                requireHandoff(session);
                if (!handoffs.claimStaffActionRetry(audit.id(), now.minus(STALE_PENDING), now)) {
                    throw new IllegalStateException(
                            "a staff reply with this Idempotency-Key is already in progress");
                }
                return new Prepared(audit.id(), session.patientPhone(), outboundKey,
                        windowOpen(clinic.id(), session.patientPhone(), now), checkedText);
            }
            requireHandoff(session);
            Optional<Episode> episode = handoffs.findLiveEpisode(clinic.id(), session.patientPhone());
            // Implicit takeover: the first staff reply to an unacknowledged
            // episode claims it and stops escalation, audited like an
            // explicit takeover (before the reply row, in audit order).
            // A reply from a different staff member than the current owner
            // (shift handover, portal inbox issue #37) likewise moves
            // ownership to the replier, so IN_PROGRESS always names the
            // staff member actually talking to the patient.
            if (episode.isPresent() && (episode.get().status() == EpisodeStatus.OPEN
                    || !checkedActor.equals(episode.get().acknowledgedBy()))) {
                handoffs.insertStaffAction(UUID.randomUUID(), clinic.id(), sessionId,
                        episode.get().id(), session.patientPhone(),
                        StaffActionKind.TAKEOVER, checkedActor, null, null,
                        StaffActionStatus.RECORDED, null, now);
                handoffs.markTakenOver(episode.get().id(), checkedActor, now);
            }
            UUID auditId = UUID.randomUUID();
            handoffs.insertStaffAction(auditId, clinic.id(), sessionId,
                    episode.map(Episode::id).orElse(null), session.patientPhone(),
                    StaffActionKind.STAFF_REPLY, checkedActor, key, outboundKey,
                    StaffActionStatus.PENDING, checkedText, now);
            return new Prepared(auditId, session.patientPhone(), outboundKey,
                    windowOpen(clinic.id(), session.patientPhone(), now), checkedText);
        });

        if (preparedOrReplay instanceof ReplyResult replay) {
            return replay;
        }
        Prepared prepared = (Prepared) preparedOrReplay;
        OutMsg message = prepared.windowOpen()
                ? templates.replyText(prepared.messageText())
                : templates.replyTemplate(clinic.name(), prepared.messageText());
        SendOutcome outcome = send(clinic, prepared, message);
        return tx.execute(status -> {
            StaffAction audit = complete(clinic.id(), prepared, outcome);
            LOG.info("HANDOFF staff reply clinic={} session={} patient={} status={} kind={}",
                    clinic.name(), sessionId, Phone.mask(prepared.patientPhone()),
                    audit.status(), message.messageType());
            return replyResult(clinic.id(), audit, prepared.windowOpen(), false);
        });
    }

    // ------------------------------------------------------------ return to bot

    /**
     * Ends the handoff: session back to {@code IDLE} with an empty context
     * (booking resumes normally), live episode closed as
     * {@code RETURNED_TO_BOT}, patient notified. The state change commits
     * before the notice is sent, so booking resumes even if the notice
     * fails; a FAILED notice can be retried with the same Idempotency-Key
     * while the session is still {@code IDLE}.
     */
    public ReturnResult returnToBot(Clinic clinic, UUID sessionId, String actor,
                                    String idempotencyKey) {
        String checkedActor = requireActor(actor);
        String key = keyOrGenerate(idempotencyKey);
        String outboundKey = "return-to-bot:" + sessionId + ":" + key;

        Object preparedOrReplay = tx.execute(status -> {
            LockedSession session = lockSession(clinic.id(), sessionId);
            Instant now = clock.instant();
            Optional<StaffAction> existing = handoffs.findStaffAction(
                    clinic.id(), sessionId, StaffActionKind.RETURN_TO_BOT, key);
            if (existing.isPresent()) {
                StaffAction audit = existing.get();
                if (audit.status() == StaffActionStatus.SENT) {
                    return returnResult(clinic.id(), audit, session.state(), true);
                }
                if (!State.IDLE.name().equals(session.state())) {
                    throw new IllegalStateException(
                            "patient is no longer idle (state " + session.state()
                                    + "); return-to-bot notice not re-sent");
                }
                if (!handoffs.claimStaffActionRetry(audit.id(), now.minus(STALE_PENDING), now)) {
                    throw new IllegalStateException(
                            "a return-to-bot with this Idempotency-Key is already in progress");
                }
                return new Prepared(audit.id(), session.patientPhone(), outboundKey,
                        windowOpen(clinic.id(), session.patientPhone(), now),
                        StaffReplyTemplate.RETURN_TO_BOT_TEXT);
            }
            requireHandoff(session);
            Optional<Episode> episode = handoffs.findLiveEpisode(clinic.id(), session.patientPhone());
            boolean transitioned = sessions.transition(sessionId, session.version(),
                    State.HUMAN_HANDOFF.name(), State.IDLE.name(), "{}");
            if (!transitioned) {
                throw new IllegalStateException(
                        "session changed concurrently; refresh the handoff queue and retry");
            }
            handoffs.closeLiveEpisodes(clinic.id(), session.patientPhone(), "RETURNED_TO_BOT", now);
            UUID auditId = UUID.randomUUID();
            handoffs.insertStaffAction(auditId, clinic.id(), sessionId,
                    episode.map(Episode::id).orElse(null), session.patientPhone(),
                    StaffActionKind.RETURN_TO_BOT, checkedActor, key, outboundKey,
                    StaffActionStatus.PENDING, StaffReplyTemplate.RETURN_TO_BOT_TEXT, now);
            return new Prepared(auditId, session.patientPhone(), outboundKey,
                    windowOpen(clinic.id(), session.patientPhone(), now),
                    StaffReplyTemplate.RETURN_TO_BOT_TEXT);
        });

        if (preparedOrReplay instanceof ReturnResult replay) {
            return replay;
        }
        Prepared prepared = (Prepared) preparedOrReplay;
        OutMsg message = prepared.windowOpen()
                ? templates.returnToBotText()
                : templates.returnToBotTemplate(clinic.name());
        SendOutcome outcome = send(clinic, prepared, message);
        return tx.execute(status -> {
            StaffAction audit = complete(clinic.id(), prepared, outcome);
            String state = sessions.findState(clinic.id(), sessionId).orElse(State.IDLE.name());
            LOG.info("HANDOFF return-to-bot clinic={} session={} patient={} notice={} kind={}",
                    clinic.name(), sessionId, Phone.mask(prepared.patientPhone()),
                    audit.status(), message.messageType());
            return returnResult(clinic.id(), audit, state, prepared.windowOpen(), false);
        });
    }

    // ------------------------------------------------------------ internals

    private SendOutcome send(Clinic clinic, Prepared prepared, OutMsg message) {
        try {
            return messenger.send(clinic, prepared.patientPhone(), prepared.outboundKey(), message);
        } catch (RuntimeException e) {
            LOG.error("HANDOFF staff send failed clinic={} patient={}",
                    clinic.name(), Phone.mask(prepared.patientPhone()), e);
            return SendOutcome.failed("DISPATCH_ERROR", e.getClass().getSimpleName());
        }
    }

    /** Completes the audit row from the send outcome; call inside a transaction. */
    private StaffAction complete(UUID clinicId, Prepared prepared, SendOutcome outcome) {
        Optional<OutboundRecord> outbound = messageLog.findOutbound(clinicId, prepared.outboundKey());
        StaffActionStatus status = outcome.deliveredOrRecorded()
                ? StaffActionStatus.SENT : StaffActionStatus.FAILED;
        handoffs.completeStaffAction(prepared.auditId(), status,
                outbound.map(OutboundRecord::id).orElse(null),
                outcome.errorCode(), outcome.errorMessage(), clock.instant());
        return handoffs.findStaffActionById(prepared.auditId()).orElseThrow();
    }

    private ReplyResult replyResult(UUID clinicId, StaffAction audit, boolean replayed) {
        Optional<OutboundRecord> outbound = audit.outboundIdempotencyKey() == null
                ? Optional.empty()
                : messageLog.findOutbound(clinicId, audit.outboundIdempotencyKey());
        String kind = outbound.map(OutboundRecord::messageType).orElse("TEXT");
        return replyResult(clinicId, audit, "TEXT".equals(kind), replayed);
    }

    private ReplyResult replyResult(UUID clinicId, StaffAction audit, boolean windowOpen,
                                    boolean replayed) {
        Optional<OutboundRecord> outbound = audit.outboundIdempotencyKey() == null
                ? Optional.empty()
                : messageLog.findOutbound(clinicId, audit.outboundIdempotencyKey());
        return new ReplyResult(audit,
                outbound.map(OutboundRecord::status).orElse(audit.status().name()),
                outbound.map(OutboundRecord::wamid).orElse(null),
                outbound.map(OutboundRecord::messageType)
                        .orElse(windowOpen ? "TEXT" : "TEMPLATE"),
                windowOpen, replayed);
    }

    private ReturnResult returnResult(UUID clinicId, StaffAction audit, String sessionState,
                                      boolean replayed) {
        Optional<OutboundRecord> outbound = audit.outboundIdempotencyKey() == null
                ? Optional.empty()
                : messageLog.findOutbound(clinicId, audit.outboundIdempotencyKey());
        String kind = outbound.map(OutboundRecord::messageType).orElse("TEXT");
        return returnResult(clinicId, audit, sessionState, "TEXT".equals(kind), replayed);
    }

    private ReturnResult returnResult(UUID clinicId, StaffAction audit, String sessionState,
                                      boolean windowOpen, boolean replayed) {
        Optional<OutboundRecord> outbound = audit.outboundIdempotencyKey() == null
                ? Optional.empty()
                : messageLog.findOutbound(clinicId, audit.outboundIdempotencyKey());
        return new ReturnResult(audit, sessionState,
                outbound.map(OutboundRecord::status).orElse(audit.status().name()),
                outbound.map(OutboundRecord::wamid).orElse(null),
                outbound.map(OutboundRecord::messageType)
                        .orElse(windowOpen ? "TEXT" : "TEMPLATE"),
                windowOpen, replayed);
    }

    private QueueItem queueItemOrNull(UUID clinicId, UUID sessionId) {
        return handoffs.queueEntry(clinicId, sessionId)
                .map(entry -> queueItem(entry, clock.instant()))
                .orElse(null);
    }

    private QueueItem queueItem(QueueEntry entry, Instant now) {
        Instant expiresAt = entry.lastInboundAt() == null
                ? null : entry.lastInboundAt().plus(CUSTOMER_SERVICE_WINDOW);
        return new QueueItem(entry, expiresAt != null && expiresAt.isAfter(now), expiresAt);
    }

    /** True while Meta's 24-hour customer-service window is open for this patient. */
    private boolean windowOpen(UUID clinicId, String patientPhone, Instant now) {
        return messageLog.latestInboundAt(clinicId, patientPhone)
                .map(latest -> latest.plus(CUSTOMER_SERVICE_WINDOW).isAfter(now))
                .orElse(false);
    }

    private LockedSession lockSession(UUID clinicId, UUID sessionId) {
        return sessions.lockById(clinicId, sessionId)
                .orElseThrow(() -> notFound(sessionId));
    }

    private static void requireHandoff(LockedSession session) {
        if (!State.HUMAN_HANDOFF.name().equals(session.state())) {
            throw new IllegalStateException(
                    "session is not in human handoff (state " + session.state() + ")");
        }
    }

    private static HandoffSessionNotFoundException notFound(UUID sessionId) {
        return new HandoffSessionNotFoundException(
                "handoff session " + sessionId + " not found in clinic");
    }

    private static String requireActor(String actor) {
        if (actor == null || actor.isBlank() || actor.strip().length() > 150) {
            throw new IllegalArgumentException(
                    "X-Admin-Actor header naming the staff member is required (1-150 characters)");
        }
        return actor.strip();
    }

    private static String requireReplyText(String text) {
        if (text == null || text.isBlank() || text.strip().length() > MAX_REPLY_CHARS) {
            throw new IllegalArgumentException(
                    "text must be 1-" + MAX_REPLY_CHARS + " characters");
        }
        return text.strip();
    }

    private static String keyOrGenerate(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return UUID.randomUUID().toString();
        }
        String key = idempotencyKey.strip();
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException(
                    "Idempotency-Key must be 1-100 characters of [A-Za-z0-9._:-]");
        }
        return key;
    }
}
