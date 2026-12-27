package com.shivam.doctordesk.portal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.conversation.State;
import com.shivam.doctordesk.handoff.HandoffSessionNotFoundException;
import com.shivam.doctordesk.handoff.StaffHandoffService;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReplyResult;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReturnResult;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.Counts;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.InboxRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.InboxStatus;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.InboundRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.OutboundRow;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;

import tools.jackson.databind.JsonNode;

/**
 * Clinic-portal human handoff inbox for reception (issue #37), on top
 * of the episodes/alerts of issue #25 and the staff queue/reply/return
 * service of issue #26 — no second handoff model.
 *
 * <p><b>Identity.</b> An inbox item {@code id} is the handoff episode
 * id. Portal status maps the episode lifecycle: {@code WAITING} =
 * OPEN (nobody took it), {@code IN_PROGRESS} = ACKNOWLEDGED (a staff
 * member owns it), {@code RESOLVED} = CLOSED. Reply/resolve act on the
 * patient's chat session through {@link StaffHandoffService}, so the
 * idempotency, audit, 24-hour-window/template and session-lock race
 * semantics of #26 are inherited, not reimplemented. The audit actor
 * is the JWT user (name, else email, else user id) — never a header.
 *
 * <p><b>Tenant and roles.</b> The clinic always comes from the JWT
 * principal; another clinic's episode id answers 404. Only
 * {@code ADMIN}/{@code RECEPTION} may use the inbox (403 for
 * {@code DOCTOR}: the inbox is the front desk's queue, and threads
 * carry full patient conversations).
 *
 * <p><b>Unread.</b> Per user: inbound patient messages after the
 * caller's read marker (migration V18), or since just before the
 * episode opened if they never opened it. Opening the thread,
 * replying and resolving advance the caller's marker.
 *
 * <p><b>24-hour window.</b> Every item/thread carries
 * {@code windowOpen}/{@code windowExpiresAt} from the patient's latest
 * inbound message, plus {@code templateRequired} and a staff-facing
 * {@code windowWarning} when the free-form window has closed: a reply
 * then goes as the approved Utility template (issue #26), never as a
 * free-form text Meta would reject.
 *
 * <p><b>Resolve.</b> The normal path returns the patient to the bot
 * (session IDLE, patient notified, audited) via #26. An alert-only
 * episode whose session never entered handoff (emergency alert), or a
 * superseded episode while a newer handoff for the same patient is
 * live, is closed on its own under the session lock with a RECORDED
 * audit entry and no patient notice — the bot is already talking to
 * the patient, or the newer handoff still owns them — so reception
 * can clear the whole queue from the portal. Resolving an already
 * resolved item is 409, except an idempotent replay with the same
 * {@code Idempotency-Key}, which returns the original outcome.
 */
@Service
public class PortalHandoffService {

    /** Largest inbox page / history page returned in one call. */
    public static final int MAX_LIMIT = 500;
    /** Suggested client poll interval for the inbox/thread (seconds). */
    public static final int POLL_AFTER_SECONDS = 5;

    private static final Duration CUSTOMER_SERVICE_WINDOW = Duration.ofHours(24);
    private static final Pattern IDEMPOTENCY_KEY =
            Pattern.compile("[A-Za-z0-9._:-]{1,100}");
    private static final String WINDOW_CLOSED_WARNING =
            "24-hour WhatsApp window closed: a free-form reply is no longer allowed; "
                    + "the reply will be sent as an approved template message.";

    /** Patient snapshot on an inbox item. */
    public record PatientView(UUID id, String name, String phone) {
    }

    /** Latest message preview on an inbox item. */
    public record LastMessage(String text, String direction, String type, Instant at) {
    }

    /** One inbox item (one handoff episode). */
    public record HandoffItem(
            UUID id, UUID sessionId, UUID clinicId, InboxStatus status,
            EpisodeStatus episodeStatus, Reason reason,
            PatientView patient, String patientName, String patientPhone,
            LastMessage lastMessage, String lastMessageText, Instant lastMessageAt,
            Instant waitingSince, Instant openedAt, Instant lastPatientMessageAt,
            long unreadCount,
            String assignedTo, Instant acknowledgedAt, String acknowledgedBy,
            Instant resolvedAt, String closeReason, int escalationCount,
            UUID activeAppointmentId, String appointmentSummary,
            String sessionState,
            boolean windowOpen, Instant windowExpiresAt,
            boolean templateRequired, String windowWarning,
            Instant updatedAt) {
    }

    /** Inbox list with tab counts and the polling contract. */
    public record InboxView(List<HandoffItem> items, Counts counts, int pollAfterSeconds) {
    }

    /** One conversation message, inbound or outbound. */
    public record MessageView(
            UUID id, String direction, String sender, String actor,
            String type, String text, String interactiveId,
            String status, String wamid, String errorCode, Instant at) {
    }

    /** Conversation thread for one inbox item. */
    public record ThreadView(
            HandoffItem handoff, List<MessageView> messages, boolean hasMore,
            boolean windowOpen, Instant windowExpiresAt,
            boolean templateRequired, String windowWarning, int pollAfterSeconds) {
    }

    /** Staff-reply outcome: updated item plus tracked WhatsApp delivery. */
    public record ReplyView(
            HandoffItem handoff, UUID auditId, String actor, String idempotencyKey,
            String deliveryStatus, String wamid, String messageKind,
            boolean windowOpen, boolean templateRequired, String windowWarning,
            boolean replayed, Instant at) {
    }

    /** Resolve outcome: updated item plus return-to-bot delivery, when sent. */
    public record ResolveView(
            HandoffItem handoff, UUID auditId, String actor, String idempotencyKey,
            String sessionState, boolean returnedToBot,
            String deliveryStatus, String wamid, String messageKind,
            boolean windowOpen, boolean templateRequired, String windowWarning,
            boolean replayed, Instant at) {
    }

    private final PortalHandoffRepository inbox;
    private final HandoffRepository handoffs;
    private final SessionRepository sessions;
    private final ClinicRepository clinics;
    private final StaffHandoffService staff;
    private final JsonSupport json;
    private final Clock clock;
    private final TransactionTemplate tx;

    public PortalHandoffService(PortalHandoffRepository inbox, HandoffRepository handoffs,
                                SessionRepository sessions, ClinicRepository clinics,
                                StaffHandoffService staff, JsonSupport json, Clock clock,
                                PlatformTransactionManager transactionManager) {
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.handoffs = Objects.requireNonNull(handoffs, "handoffs");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.clinics = Objects.requireNonNull(clinics, "clinics");
        this.staff = Objects.requireNonNull(staff, "staff");
        this.json = Objects.requireNonNull(json, "json");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tx = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    // ------------------------------------------------------------ inbox list / detail

    /** Inbox for the caller's clinic, optionally filtered by status. */
    public InboxView list(ClinicPrincipal principal, InboxStatus status, int limit) {
        requireInboxRole(principal);
        requireLimit(limit);
        Instant now = clock.instant();
        List<HandoffItem> items = inbox.list(principal.clinicId(), principal.userId(),
                        status, limit).stream()
                .map(row -> toItem(row, now))
                .toList();
        return new InboxView(items, inbox.counts(principal.clinicId()), POLL_AFTER_SECONDS);
    }

    /** One inbox item; 404 for another clinic's id. */
    public HandoffItem get(ClinicPrincipal principal, UUID handoffId) {
        requireInboxRole(principal);
        return toItem(requireRow(principal, handoffId), clock.instant());
    }

    // ------------------------------------------------------------ conversation history

    /**
     * Conversation history (inbound + outbound, chronological, latest
     * {@code limit} messages) with the context reception needs. The
     * full patient conversation is shown, not only the handoff window,
     * so staff see what the bot already discussed. Opening the thread
     * marks it read for the caller (their unread count for this item
     * becomes 0; other users' counts are untouched).
     */
    public ThreadView messages(ClinicPrincipal principal, UUID handoffId, int limit) {
        requireInboxRole(principal);
        requireLimit(limit);
        InboxRow row = requireRow(principal, handoffId);
        // Fetch one extra of each direction to know whether older
        // messages exist beyond the returned page.
        List<InboundRow> inbound = inbox.inboundHistory(
                principal.clinicId(), row.patientPhone(), limit + 1);
        List<OutboundRow> outbound = inbox.outboundHistory(
                principal.clinicId(), row.patientPhone(), limit + 1);
        List<MessageView> merged = new ArrayList<>(inbound.size() + outbound.size());
        inbound.forEach(message -> merged.add(toMessage(message)));
        outbound.forEach(message -> merged.add(toMessage(message)));
        merged.sort(Comparator.comparing(MessageView::at)
                .thenComparing(message -> message.id().toString()));
        boolean hasMore = merged.size() > limit;
        List<MessageView> page = hasMore
                ? merged.subList(merged.size() - limit, merged.size())
                : merged;
        Instant now = clock.instant();
        if (row.lastInboundAt() != null) {
            inbox.markRead(principal.clinicId(), handoffId, principal.userId(),
                    row.lastInboundAt());
        }
        HandoffItem item = toItem(requireRow(principal, handoffId), now);
        return new ThreadView(item, List.copyOf(page), hasMore,
                item.windowOpen(), item.windowExpiresAt(), item.templateRequired(),
                item.windowWarning(), POLL_AFTER_SECONDS);
    }

    /** Marks the thread read for the caller without fetching history. */
    public HandoffItem markRead(ClinicPrincipal principal, UUID handoffId) {
        requireInboxRole(principal);
        InboxRow row = requireRow(principal, handoffId);
        if (row.lastInboundAt() != null) {
            inbox.markRead(principal.clinicId(), handoffId, principal.userId(),
                    row.lastInboundAt());
        }
        return toItem(requireRow(principal, handoffId), clock.instant());
    }

    // ------------------------------------------------------------ reply

    /**
     * Staff reply from the portal: sends WhatsApp via the issue #26
     * service (idempotent on {@code Idempotency-Key}, template outside
     * the 24-hour window), marks the item IN_PROGRESS owned by the
     * caller, and audits with the JWT identity. A replay of an
     * already-sent key returns the original outcome even after resolve;
     * the same key with different text is 409.
     */
    public ReplyView reply(ClinicPrincipal principal, UUID handoffId, String text,
                           String idempotencyKey) {
        requireInboxRole(principal);
        requireIdempotencyKey(idempotencyKey);
        InboxRow row = requireRow(principal, handoffId);
        Clinic clinic = requireClinic(principal);
        UUID sessionId = requireSession(row);
        String actor = actor(principal);
        // An idempotent replay must reach the #26 service even when the
        // item has since resolved; a fresh reply needs a live handoff
        // owned by this episode, not a newer one for the same patient.
        Optional<StaffAction> existingReply = idempotencyKey == null
                || idempotencyKey.isBlank()
                ? Optional.empty()
                : handoffs.findStaffAction(principal.clinicId(), sessionId,
                        StaffActionKind.STAFF_REPLY, idempotencyKey.strip());
        if (existingReply.isPresent() && existingReply.get().episodeId() != null
                && !existingReply.get().episodeId().equals(handoffId)) {
            throw PortalException.conflict(
                    "Idempotency-Key was already used for a reply on a different handoff.");
        }
        boolean replay = existingReply.isPresent();
        if (!replay) {
            if (row.episodeStatus() == EpisodeStatus.CLOSED) {
                throw PortalException.conflict(
                        "This handoff is already resolved; the patient is back with the bot.");
            }
            if (!State.HUMAN_HANDOFF.name().equals(row.sessionState())) {
                throw PortalException.conflict(
                        "The patient is not in human handoff (state " + row.sessionState()
                                + "); a staff reply cannot be sent from this inbox item.");
            }
            requireCurrentEpisode(principal, row);
        }
        ReplyResult result;
        try {
            result = staff.reply(clinic, sessionId, actor, text, idempotencyKey);
        } catch (HandoffSessionNotFoundException e) {
            throw PortalException.notFound("Handoff not found in this clinic.");
        } catch (IllegalStateException e) {
            throw PortalException.conflict(e.getMessage());
        }
        if (row.lastInboundAt() != null) {
            inbox.markRead(principal.clinicId(), handoffId, principal.userId(),
                    row.lastInboundAt());
        }
        HandoffItem item = toItem(requireRow(principal, handoffId), clock.instant());
        return new ReplyView(item, result.audit().id(), result.audit().actor(),
                result.audit().idempotencyKey(), result.deliveryStatus(), result.wamid(),
                result.messageKind(), result.windowOpen(), !result.windowOpen(),
                result.windowOpen() ? null : WINDOW_CLOSED_WARNING,
                result.replayed(), result.audit().createdAt());
    }

    // ------------------------------------------------------------ resolve

    /**
     * Resolve: return the patient to the bot (session IDLE/menu, patient
     * notified, audit entry) via issue #26, or close an alert-only /
     * superseded episode on its own (see class javadoc). Idempotent on
     * {@code Idempotency-Key}; a second resolve with a different key is
     * 409. Racing a patient message serialises on the session lock: the
     * message is recorded during handoff (bot silent) and the resolve
     * then hands back, or the resolve wins and the message is handled
     * by the bot in IDLE — never both, never lost.
     */
    public ResolveView resolve(ClinicPrincipal principal, UUID handoffId,
                               String idempotencyKey) {
        requireInboxRole(principal);
        requireIdempotencyKey(idempotencyKey);
        InboxRow row = requireRow(principal, handoffId);
        Clinic clinic = requireClinic(principal);
        UUID sessionId = requireSession(row);
        String actor = actor(principal);
        String key = idempotencyKey == null || idempotencyKey.isBlank()
                ? UUID.randomUUID().toString() : idempotencyKey.strip();

        Optional<Episode> live = handoffs.findLiveEpisode(
                principal.clinicId(), row.patientPhone());
        boolean currentEpisode = live.isPresent() && live.get().id().equals(handoffId);
        boolean inHandoff = State.HUMAN_HANDOFF.name().equals(row.sessionState());

        // A key that resolved a different (earlier) handoff for this
        // patient must never silently "resolve" this one by replay.
        Optional<StaffAction> existing = handoffs.findStaffAction(
                principal.clinicId(), sessionId, StaffActionKind.RETURN_TO_BOT, key);
        if (existing.isPresent() && existing.get().episodeId() != null
                && !existing.get().episodeId().equals(handoffId)) {
            throw PortalException.conflict(
                    "Idempotency-Key was already used to resolve a different handoff.");
        }
        if (currentEpisode && inHandoff) {
            return returnToBot(principal, handoffId, clinic, sessionId, actor, key, row);
        }
        // Replay of a return-to-bot that already resolved this item, or
        // a FAILED notice retry while the patient is still IDLE: the
        // #26 service owns those outcomes.
        if (existing.isPresent()
                && existing.get().status() != StaffActionStatus.RECORDED) {
            return returnToBot(principal, handoffId, clinic, sessionId, actor, key, row);
        }
        if (row.episodeStatus() == EpisodeStatus.CLOSED) {
            if (existing.isPresent()) {
                // Replay of an alert-only close with the same key.
                HandoffItem item = toItem(row, clock.instant());
                return new ResolveView(item, existing.get().id(), existing.get().actor(),
                        existing.get().idempotencyKey(), row.sessionState(), false,
                        null, null, null, item.windowOpen(), item.templateRequired(),
                        item.windowWarning(), true, existing.get().createdAt());
            }
            throw PortalException.conflict("This handoff is already resolved.");
        }
        return closeAlertOnly(principal, handoffId, sessionId, actor, key, row);
    }

    private ResolveView returnToBot(ClinicPrincipal principal, UUID handoffId, Clinic clinic,
                                    UUID sessionId, String actor, String key, InboxRow row) {
        ReturnResult result;
        try {
            result = staff.returnToBot(clinic, sessionId, actor, key);
        } catch (HandoffSessionNotFoundException e) {
            throw PortalException.notFound("Handoff not found in this clinic.");
        } catch (IllegalStateException e) {
            throw PortalException.conflict(e.getMessage());
        }
        if (row.lastInboundAt() != null) {
            inbox.markRead(principal.clinicId(), handoffId, principal.userId(),
                    row.lastInboundAt());
        }
        HandoffItem item = toItem(requireRow(principal, handoffId), clock.instant());
        return new ResolveView(item, result.audit().id(), result.audit().actor(),
                result.audit().idempotencyKey(), result.sessionState(), true,
                result.deliveryStatus(), result.wamid(), result.messageKind(),
                result.windowOpen(), !result.windowOpen(),
                result.windowOpen() ? null : WINDOW_CLOSED_WARNING,
                result.replayed(), result.audit().createdAt());
    }

    /**
     * Closes an alert-only/superseded episode under the session lock —
     * the same lock the conversation flow takes per patient message —
     * re-checking inside the transaction, so a patient message or a
     * second resolver racing this close serialises instead of
     * double-closing or losing the message. Audited as a RECORDED
     * RETURN_TO_BOT staff action; no patient notice is sent.
     */
    private ResolveView closeAlertOnly(ClinicPrincipal principal, UUID handoffId,
                                       UUID sessionId, String actor, String key,
                                       InboxRow row) {
        Instant now = clock.instant();
        record Closed(StaffAction audit, boolean replayed) {
        }
        Closed closed = tx.execute(status -> {
            sessions.lockById(principal.clinicId(), sessionId)
                    .orElseThrow(() -> PortalException.notFound(
                            "Handoff not found in this clinic."));
            Optional<StaffAction> existing = handoffs.findStaffAction(
                    principal.clinicId(), sessionId, StaffActionKind.RETURN_TO_BOT, key);
            if (existing.isPresent()) {
                return new Closed(existing.get(), true);
            }
            if (!inbox.closeEpisode(principal.clinicId(), handoffId,
                    "RESOLVED_FROM_PORTAL", now)) {
                throw PortalException.conflict("This handoff is already resolved.");
            }
            UUID auditId = UUID.randomUUID();
            handoffs.insertStaffAction(auditId, principal.clinicId(), sessionId, handoffId,
                    row.patientPhone(), StaffActionKind.RETURN_TO_BOT, actor, key, null,
                    StaffActionStatus.RECORDED, null, now);
            return new Closed(handoffs.findStaffActionById(auditId).orElseThrow(), false);
        });
        StaffAction audit = closed.audit();
        boolean replayed = closed.replayed();
        if (row.lastInboundAt() != null) {
            inbox.markRead(principal.clinicId(), handoffId, principal.userId(),
                    row.lastInboundAt());
        }
        HandoffItem item = toItem(requireRow(principal, handoffId), clock.instant());
        return new ResolveView(item, audit.id(), audit.actor(), audit.idempotencyKey(),
                item.sessionState(), false, null, null, null,
                item.windowOpen(), item.templateRequired(), item.windowWarning(),
                replayed, audit.createdAt());
    }

    // ------------------------------------------------------------ internals

    private void requireCurrentEpisode(ClinicPrincipal principal, InboxRow row) {
        Optional<Episode> live = handoffs.findLiveEpisode(
                principal.clinicId(), row.patientPhone());
        if (live.isPresent() && !live.get().id().equals(row.episodeId())) {
            throw PortalException.conflict(
                    "A newer handoff for this patient is active; open that inbox item instead.");
        }
    }

    private InboxRow requireRow(ClinicPrincipal principal, UUID handoffId) {
        if (handoffId == null) {
            throw PortalException.badRequest("handoff id is required");
        }
        return inbox.find(principal.clinicId(), principal.userId(), handoffId)
                .orElseThrow(() -> PortalException.notFound(
                        "Handoff not found in this clinic."));
    }

    private Clinic requireClinic(ClinicPrincipal principal) {
        return clinics.findActiveById(principal.clinicId())
                .orElseThrow(() -> PortalException.notFound(
                        "Clinic not found or not active."));
    }

    private static UUID requireSession(InboxRow row) {
        if (row.sessionId() == null) {
            throw PortalException.conflict(
                    "The patient's chat session no longer exists; this handoff cannot be actioned.");
        }
        return row.sessionId();
    }

    private static void requireInboxRole(ClinicPrincipal principal) {
        if (principal == null) {
            throw PortalException.badRequest("A clinic login is required.");
        }
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
    }

    private static void requireIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()
                && !IDEMPOTENCY_KEY.matcher(idempotencyKey.strip()).matches()) {
            throw PortalException.badRequest(
                    "Idempotency-Key must be 1-100 characters of [A-Za-z0-9._:-]");
        }
    }

    private static void requireLimit(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw PortalException.badRequest(
                    "limit must be between 1 and " + MAX_LIMIT);
        }
    }

    /** Audit/staff identity from the JWT: name, else email, else user id. */
    private static String actor(ClinicPrincipal principal) {
        if (principal.name() != null && !principal.name().isBlank()) {
            return principal.name().strip();
        }
        if (principal.email() != null && !principal.email().isBlank()) {
            return principal.email().strip();
        }
        return principal.userId().toString();
    }

    private HandoffItem toItem(InboxRow row, Instant now) {
        Instant windowExpiresAt = row.lastInboundAt() == null
                ? null : row.lastInboundAt().plus(CUSTOMER_SERVICE_WINDOW);
        boolean windowOpen = windowExpiresAt != null && windowExpiresAt.isAfter(now);
        LastMessage last = lastMessage(row);
        return new HandoffItem(
                row.episodeId(), row.sessionId(), row.clinicId(), row.status(),
                row.episodeStatus(), row.reason(),
                new PatientView(row.patientId(), row.patientName(), row.patientPhone()),
                row.patientName(), row.patientPhone(),
                last, last == null ? null : last.text(), last == null ? null : last.at(),
                row.openedAt(), row.openedAt(), row.lastPatientMessageAt(),
                row.unreadCount(),
                row.acknowledgedBy(), row.acknowledgedAt(), row.acknowledgedBy(),
                row.closedAt(), row.closeReason(), row.escalationCount(),
                row.activeAppointmentId(), row.appointmentSummary(),
                row.sessionState(),
                windowOpen, windowExpiresAt, !windowOpen,
                windowOpen ? null : WINDOW_CLOSED_WARNING,
                row.episodeUpdatedAt());
    }

    private LastMessage lastMessage(InboxRow row) {
        boolean inboundLatest = row.lastInboundAt() != null
                && (row.lastOutboundAt() == null
                        || !row.lastInboundAt().isBefore(row.lastOutboundAt()));
        if (inboundLatest) {
            return new LastMessage(
                    inboundText(row.lastInboundText(), row.lastInboundType(),
                            row.lastInboundInteractiveId()),
                    "INBOUND", row.lastInboundType(), row.lastInboundAt());
        }
        if (row.lastOutboundAt() != null) {
            String text = row.lastOutboundStaffText() != null
                    ? row.lastOutboundStaffText()
                    : outboundText(row.lastOutboundPayloadJson(), row.lastOutboundType());
            return new LastMessage(text, "OUTBOUND", row.lastOutboundType(),
                    row.lastOutboundAt());
        }
        return null;
    }

    private MessageView toMessage(InboundRow message) {
        return new MessageView(message.id(), "INBOUND", "PATIENT", null,
                message.msgType(),
                inboundText(message.textBody(), message.msgType(), message.interactiveId()),
                message.interactiveId(), "RECEIVED", message.wamid(), null,
                message.receivedAt());
    }

    private MessageView toMessage(OutboundRow message) {
        boolean staffSent = message.staffActor() != null;
        String text = message.staffText() != null
                ? message.staffText()
                : outboundText(message.payloadJson(), message.messageType());
        return new MessageView(message.id(), "OUTBOUND", staffSent ? "STAFF" : "BOT",
                message.staffActor(), message.messageType(), text, null,
                message.status(), message.wamid(), message.errorCode(), message.createdAt());
    }

    /** Display text for an inbound message; media/interactive get a label. */
    private static String inboundText(String textBody, String msgType, String interactiveId) {
        if (textBody != null && !textBody.isBlank()) {
            return textBody;
        }
        if (interactiveId != null && !interactiveId.isBlank()) {
            return "Selected: " + interactiveId;
        }
        if (msgType != null && !"TEXT".equalsIgnoreCase(msgType)) {
            return "Unsupported media: " + msgType;
        }
        return textBody;
    }

    /**
     * Display text for an outbound payload: free-form body, interactive
     * body, or template body parameters (the staff-reply template's
     * second parameter is the staff message; other templates join their
     * parameters). Unparseable payloads degrade to a type label, never
     * an error — history must stay readable.
     */
    private String outboundText(String payloadJson, String messageType) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return messageType == null ? null : "[" + messageType.toLowerCase() + " message]";
        }
        try {
            JsonNode root = json.readTree(payloadJson);
            if (root.isTextual()) {
                // Double-encoded payload (JSON string containing JSON).
                root = json.readTree(root.asText());
            }
            // Test/fake payloads may wrap the content; production is flat.
            JsonNode content = root.has("content") ? root.get("content") : root;
            String text = textAt(content, "text", "body");
            if (text != null) {
                return text;
            }
            text = textAt(content, "interactive", "body", "text");
            if (text != null) {
                return text;
            }
            JsonNode template = content.get("template");
            if (template != null) {
                String fromTemplate = templateText(template);
                if (fromTemplate != null) {
                    return fromTemplate;
                }
                String name = textAt(template, "name");
                return name == null ? "[template message]" : "[template: " + name + "]";
            }
        } catch (RuntimeException unreadablePayload) {
            // Fall through to the type label below.
        }
        return messageType == null ? null : "[" + messageType.toLowerCase() + " message]";
    }

    private static String templateText(JsonNode template) {
        JsonNode components = template.get("components");
        if (components == null || !components.isArray()) {
            return null;
        }
        List<String> params = new ArrayList<>();
        for (JsonNode component : components) {
            if (!"body".equals(textAt(component, "type"))) {
                continue;
            }
            JsonNode parameters = component.get("parameters");
            if (parameters == null || !parameters.isArray()) {
                continue;
            }
            for (JsonNode parameter : parameters) {
                String value = textAt(parameter, "text");
                if (value != null) {
                    params.add(value);
                }
            }
        }
        if (params.isEmpty()) {
            return null;
        }
        // Staff-reply/return template: {{1}} clinic, {{2}} staff message.
        if ("handoff_staff_reply_v1".equals(textAt(template, "name")) && params.size() > 1) {
            return params.get(1);
        }
        return String.join(" ", params);
    }

    private static String textAt(JsonNode node, String... path) {
        JsonNode current = node;
        for (String field : path) {
            if (current == null) {
                return null;
            }
            current = current.get(field);
        }
        return current != null && current.isTextual() && !current.asText().isBlank()
                ? current.asText() : null;
    }
}
