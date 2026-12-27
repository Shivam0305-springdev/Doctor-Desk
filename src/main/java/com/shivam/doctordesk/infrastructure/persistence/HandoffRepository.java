package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Persistence for human-handoff episodes and staff notifications
 * (migration V12, issue #25), the staff handoff queue and the staff-action
 * audit trail (migration V13, issue #26), following the
 * {@link NotificationOutboxRepository} JdbcClient + record pattern.
 *
 * <p>An {@link Episode} is created exactly once per handoff entry: the
 * insert is guarded by {@code WHERE NOT EXISTS} an OPEN episode for the
 * same clinic + patient phone, with the partial unique index
 * {@code uq_handoff_episode_open} as the database backstop, so repeat
 * patient messages during {@code HUMAN_HANDOFF} can never create a second
 * episode or re-notify staff. Each staff alert (initial + escalations, per
 * configured contact) is a {@link Notification} row whose idempotency key
 * {@code handoff:<episodeId>:<kind>:<escalationNumber>:<staffContactId>}
 * is unique and is also passed to {@code t_outbound_messages}, so retried
 * dispatch cannot message a staff number twice. Delivery outcomes
 * (attempts, status, last error) are persisted here so failures stay
 * visible on the admin handoff list instead of disappearing into a log.
 */
@Repository
public class HandoffRepository {

    /** Why the patient was routed to a human (mirrors the V12 check constraint). */
    public enum Reason {
        RECEPTION_COMMAND, UNRECOGNISED_TEXT, UNSUPPORTED_MEDIA, EMERGENCY
    }

    /** OPEN (escalating until acknowledged/closed) -&gt; ACKNOWLEDGED -&gt; CLOSED. */
    public enum EpisodeStatus {
        OPEN, ACKNOWLEDGED, CLOSED
    }

    /** The first staff alert for an episode, and each re-notify after it. */
    public enum NotificationKind {
        INITIAL, ESCALATION
    }

    /** QUEUED -&gt; SENDING (claimed) -&gt; SENT, back to QUEUED for retry, or FAILED (terminal). */
    public enum NotificationStatus {
        QUEUED, SENDING, SENT, FAILED
    }

    /** A configured clinic staff WhatsApp number that receives handoff alerts. */
    public record StaffContact(UUID id, UUID clinicId, String label, String phoneE164,
                               boolean active, Instant createdAt, Instant updatedAt) {
    }

    /** Per-clinic handoff settings (currently the escalation delay). */
    public record Settings(UUID clinicId, int escalationMinutes) {
    }

    /** One handoff episode with the patient/appointment snapshot taken at entry. */
    public record Episode(UUID id, UUID clinicId, UUID patientId, String patientPhone,
                          String patientName, Reason reason, String lastMessageSummary,
                          UUID activeAppointmentId, String appointmentSummary,
                          EpisodeStatus status, Instant openedAt, Instant lastPatientMessageAt,
                          int escalationCount, Instant nextEscalationAt,
                          Instant acknowledgedAt, String acknowledgedBy,
                          Instant closedAt, String closeReason,
                          Instant createdAt, Instant updatedAt) {
    }

    /** One staff notification (initial or escalation) for one contact. */
    public record Notification(UUID id, UUID episodeId, UUID clinicId, UUID staffContactId,
                               String recipientPhone, NotificationKind kind, int escalationNumber,
                               String idempotencyKey, NotificationStatus status, int attempts,
                               Instant nextAttemptAt, Instant claimedAt, Instant sentAt,
                               String lastErrorCode, String lastErrorMessage,
                               Instant createdAt, Instant updatedAt) {
    }

    /** A due notification joined with its episode snapshot, ready to dispatch. */
    public record DueNotification(Notification notification, Episode episode) {
    }

    /** What a staff member did with a handoff session (issue #26). */
    public enum StaffActionKind {
        TAKEOVER, STAFF_REPLY, RETURN_TO_BOT
    }

    /** RECORDED (takeover) -&gt; PENDING (send in flight) -&gt; SENT / FAILED. */
    public enum StaffActionStatus {
        RECORDED, PENDING, SENT, FAILED
    }

    /**
     * One row of the staff handoff queue: a session in {@code HUMAN_HANDOFF}
     * joined with its live episode (OPEN preferred over ACKNOWLEDGED, since
     * an acknowledged emergency episode can coexist with a fresh open one),
     * the patient row, and the latest inbound message. Episode fields are
     * null for a legacy session with no live episode; staff can still reply
     * to and return such a session.
     */
    public record QueueEntry(UUID sessionId, UUID clinicId, UUID patientId, String patientName,
                             String patientPhone, UUID episodeId, EpisodeStatus episodeStatus,
                             Reason reason, Instant waitingSince, String lastMessage,
                             String lastMessageType, Instant lastPatientMessageAt,
                             Instant lastInboundAt, UUID activeAppointmentId,
                             String appointmentSummary, Instant acknowledgedAt,
                             String acknowledgedBy, int escalationCount,
                             long sessionVersion, Instant sessionUpdatedAt) {
    }

    /** One auditable staff action (takeover / reply / return-to-bot). */
    public record StaffAction(UUID id, UUID clinicId, UUID sessionId, UUID episodeId,
                              String patientPhone, StaffActionKind action, String actor,
                              String idempotencyKey, String outboundIdempotencyKey,
                              UUID outboundMessageId, StaffActionStatus status,
                              String messageText, String errorCode, String errorMessage,
                              Instant createdAt, Instant updatedAt, Instant completedAt) {
    }

    /** Snapshot needed to open an episode; built by the conversation layer. */
    public record NewEpisode(UUID clinicId, UUID patientId, String patientPhone, String patientName,
                             Reason reason, String lastMessageSummary,
                             UUID activeAppointmentId, String appointmentSummary) {
    }

    private final JdbcClient jdbc;

    public HandoffRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Idempotency key for one staff alert; also the t_outbound_messages key. */
    public static String idempotencyKey(UUID episodeId, NotificationKind kind, int escalationNumber,
                                        UUID staffContactId) {
        return "handoff:" + Objects.requireNonNull(episodeId, "episodeId")
                + ":" + kind.name().toLowerCase(java.util.Locale.ROOT)
                + ":" + escalationNumber
                + ":" + (staffContactId == null ? "none" : staffContactId);
    }

    // ------------------------------------------------------------ staff contacts / settings

    public List<StaffContact> listContacts(UUID clinicId, boolean activeOnly) {
        String sql = CONTACT_SELECT + " WHERE clinic_id = :c"
                + (activeOnly ? " AND is_active = TRUE" : "")
                + " ORDER BY is_active DESC, label, phone_e164";
        return jdbc.sql(sql).param("c", clinicId)
                .query(HandoffRepository::mapContact).list();
    }

    public List<StaffContact> activeContacts(UUID clinicId) {
        return listContacts(clinicId, true);
    }

    public Optional<StaffContact> findContact(UUID clinicId, UUID contactId) {
        return jdbc.sql(CONTACT_SELECT + " WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId).param("id", contactId)
                .query(HandoffRepository::mapContact).optional();
    }

    /**
     * Adds a staff contact, or reactivates/renames the existing row for the
     * same clinic + phone (the unique constraint makes re-adding a number
     * idempotent instead of an error staff must debug).
     */
    public StaffContact upsertContact(UUID clinicId, String label, String phoneE164) {
        // Update-then-insert instead of ON CONFLICT DO UPDATE so the H2
        // test suite exercises this exact SQL; the unique constraint is
        // the backstop if two admins add the same number concurrently.
        int updated = jdbc.sql("""
                        UPDATE t_clinic_notification_contacts
                        SET label = :label, is_active = TRUE, updated_at = NOW()
                        WHERE clinic_id = :c AND phone_e164 = :phone
                        """)
                .param("c", clinicId).param("label", label).param("phone", phoneE164)
                .update();
        if (updated == 0) {
            jdbc.sql("""
                            INSERT INTO t_clinic_notification_contacts (id, clinic_id, label, phone_e164)
                            SELECT :id, :c, :label, :phone
                            WHERE NOT EXISTS (
                                SELECT 1 FROM t_clinic_notification_contacts
                                WHERE clinic_id = :c AND phone_e164 = :phone)
                            """)
                    .param("id", UUID.randomUUID()).param("c", clinicId)
                    .param("label", label).param("phone", phoneE164)
                    .update();
        }
        return jdbc.sql(CONTACT_SELECT + " WHERE clinic_id = :c AND phone_e164 = :phone")
                .param("c", clinicId).param("phone", phoneE164)
                .query(HandoffRepository::mapContact).single();
    }

    /** Soft-deletes a contact; already-queued notifications keep their phone snapshot. */
    public boolean deactivateContact(UUID clinicId, UUID contactId) {
        return jdbc.sql("""
                        UPDATE t_clinic_notification_contacts
                        SET is_active = FALSE, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id AND is_active = TRUE
                        """)
                .param("c", clinicId).param("id", contactId).update() > 0;
    }

    public Optional<Settings> settings(UUID clinicId) {
        return jdbc.sql("""
                        SELECT id, handoff_escalation_minutes FROM t_clinic_master
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("c", clinicId)
                .query((rs, i) -> new Settings(rs.getObject("id", UUID.class),
                        rs.getInt("handoff_escalation_minutes")))
                .optional();
    }

    public boolean updateEscalationMinutes(UUID clinicId, int escalationMinutes) {
        return jdbc.sql("""
                        UPDATE t_clinic_master
                        SET handoff_escalation_minutes = :m, updated_at = NOW()
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("m", escalationMinutes).param("c", clinicId).update() > 0;
    }

    // ------------------------------------------------------------ episodes

    /**
     * Opens an episode unless one is already OPEN for this clinic + patient
     * phone. Returns the open episode either way; {@code created} in the
     * result says whether this call opened it (and therefore must enqueue
     * the initial staff notifications).
     */
    public record OpenResult(Episode episode, boolean created) {
    }

    public OpenResult openEpisode(NewEpisode episode, Instant now, Instant nextEscalationAt) {
        Objects.requireNonNull(episode, "episode");
        Objects.requireNonNull(now, "now");
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                        INSERT INTO t_handoff_episodes
                            (id, clinic_id, patient_id, patient_phone, patient_name, reason,
                             last_message_summary, active_appointment_id, appointment_summary,
                             status, opened_at, last_patient_message_at, next_escalation_at)
                        SELECT :id, :c, :patient, :phone, :name, :reason, :summary,
                               CAST(:appt AS uuid), :apptSummary, 'OPEN', :now, :now, :next
                        WHERE NOT EXISTS (
                            SELECT 1 FROM t_handoff_episodes
                            WHERE clinic_id = :c AND patient_phone = :phone AND status = 'OPEN')
                        """)
                .param("id", id)
                .param("c", episode.clinicId())
                .param("patient", episode.patientId())
                .param("phone", episode.patientPhone())
                .param("name", cut(episode.patientName(), 150), Types.VARCHAR)
                .param("reason", episode.reason().name())
                .param("summary", cut(episode.lastMessageSummary(), 1000), Types.VARCHAR)
                .param("appt", episode.activeAppointmentId() == null
                        ? null : episode.activeAppointmentId().toString(), Types.VARCHAR)
                .param("apptSummary", cut(episode.appointmentSummary(), 300), Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .param("next", nextEscalationAt == null ? null : Timestamp.from(nextEscalationAt),
                        Types.TIMESTAMP)
                .update();
        Episode open = findOpenEpisode(episode.clinicId(), episode.patientPhone())
                .orElseThrow(() -> new IllegalStateException("handoff episode vanished after open"));
        return new OpenResult(open, inserted > 0);
    }

    public Optional<Episode> findOpenEpisode(UUID clinicId, String patientPhone) {
        return jdbc.sql(EPISODE_SELECT + """
                         WHERE clinic_id = :c AND patient_phone = :phone AND status = 'OPEN'
                        """)
                .param("c", clinicId).param("phone", patientPhone)
                .query(HandoffRepository::mapEpisode).optional();
    }

    public Optional<Episode> findEpisode(UUID clinicId, UUID episodeId) {
        return jdbc.sql(EPISODE_SELECT + " WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId).param("id", episodeId)
                .query(HandoffRepository::mapEpisode).optional();
    }

    /** Admin list for one clinic, newest first; {@code status} null means all. */
    public List<Episode> listEpisodes(UUID clinicId, EpisodeStatus status, int limit) {
        String sql = EPISODE_SELECT + " WHERE clinic_id = :c"
                + (status == null ? "" : " AND status = :status")
                + " ORDER BY opened_at DESC, id LIMIT :limit";
        var query = jdbc.sql(sql).param("c", clinicId).param("limit", Math.max(1, limit));
        if (status != null) {
            query = query.param("status", status.name());
        }
        return query.query(HandoffRepository::mapEpisode).list();
    }

    /** Records that the patient messaged again during handoff (never re-notifies). */
    public void touchPatientMessage(UUID clinicId, String patientPhone, Instant now) {
        jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET last_patient_message_at = :now, updated_at = NOW()
                        WHERE clinic_id = :c AND patient_phone = :phone
                          AND status IN ('OPEN', 'ACKNOWLEDGED')
                        """)
                .param("now", Timestamp.from(now)).param("c", clinicId).param("phone", patientPhone)
                .update();
    }

    /**
     * Closes any live episode for the patient when the chat leaves
     * HUMAN_HANDOFF (menu, cancel/reschedule tap, 12-hour timeout), so a
     * later handoff entry opens — and notifies — as a fresh episode.
     * Queued-but-unsent notifications of a closed episode are skipped at
     * dispatch time, never sent stale.
     */
    public int closeLiveEpisodes(UUID clinicId, String patientPhone, String closeReason, Instant now) {
        return jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET status = 'CLOSED', closed_at = :now, close_reason = :reason,
                            next_escalation_at = NULL, updated_at = NOW()
                        WHERE clinic_id = :c AND patient_phone = :phone
                          AND status IN ('OPEN', 'ACKNOWLEDGED')
                        """)
                .param("now", Timestamp.from(now)).param("reason", cut(closeReason, 50))
                .param("c", clinicId).param("phone", patientPhone)
                .update();
    }

    /**
     * Staff acknowledgement: stops escalation. Only an OPEN episode can be
     * acknowledged; acknowledging twice (or a closed episode) changes
     * nothing and returns false, so the admin API can answer idempotently
     * from the current row.
     */
    public boolean acknowledge(UUID clinicId, UUID episodeId, String acknowledgedBy, Instant now) {
        return jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET status = 'ACKNOWLEDGED', acknowledged_at = :now,
                            acknowledged_by = :by, next_escalation_at = NULL, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id AND status = 'OPEN'
                        """)
                .param("now", Timestamp.from(now))
                .param("by", cut(acknowledgedBy, 150), Types.VARCHAR)
                .param("c", clinicId).param("id", episodeId)
                .update() > 0;
    }

    /**
     * Upgrades an already-open episode to EMERGENCY (patient sent an
     * emergency keyword during handoff): the reason and summary are
     * refreshed so the immediate escalation alert carries the emergency
     * context. Returns false when the episode was already an emergency
     * alert, so repeat emergency messages do not re-notify either.
     */
    public boolean upgradeToEmergency(UUID episodeId, String lastMessageSummary, Instant now) {
        return jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET reason = 'EMERGENCY', last_message_summary = :summary,
                            last_patient_message_at = :now, updated_at = NOW()
                        WHERE id = :id AND status = 'OPEN' AND reason <> 'EMERGENCY'
                        """)
                .param("summary", cut(lastMessageSummary, 1000), Types.VARCHAR)
                .param("now", Timestamp.from(now)).param("id", episodeId)
                .update() > 0;
    }

    // ------------------------------------------------------------ notifications

    /**
     * Enqueues one staff notification; returns true only when this call
     * inserted it. The unique idempotency key (and the
     * episode/contact/kind/escalation constraint) make a retried enqueue a
     * no-op instead of a duplicate staff message. A terminally FAILED row
     * (e.g. no staff contact configured) is enqueued with its error so the
     * failure is visible, never silently dropped.
     */
    public boolean enqueueNotification(Episode episode, StaffContact contact, NotificationKind kind,
                                       int escalationNumber, NotificationStatus initialStatus,
                                       String errorCode, String errorMessage, Instant now) {
        Objects.requireNonNull(episode, "episode");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(initialStatus, "initialStatus");
        Objects.requireNonNull(now, "now");
        String key = idempotencyKey(episode.id(), kind, escalationNumber,
                contact == null ? null : contact.id());
        int inserted = jdbc.sql("""
                        INSERT INTO t_handoff_notifications
                            (id, episode_id, clinic_id, staff_contact_id, recipient_phone,
                             kind, escalation_number, idempotency_key, status, next_attempt_at,
                             last_error_code, last_error_message)
                        SELECT :id, :episode, :c, CAST(:contact AS uuid), :phone,
                               :kind, :num, :key, :status, :now, :ec, :em
                        WHERE NOT EXISTS (
                            SELECT 1 FROM t_handoff_notifications WHERE idempotency_key = :key)
                        """)
                .param("id", UUID.randomUUID())
                .param("episode", episode.id())
                .param("c", episode.clinicId())
                .param("contact", contact == null ? null : contact.id().toString(), Types.VARCHAR)
                .param("phone", contact == null ? null : contact.phoneE164(), Types.VARCHAR)
                .param("kind", kind.name())
                .param("num", escalationNumber)
                .param("key", key)
                .param("status", initialStatus.name())
                .param("now", Timestamp.from(now))
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update();
        return inserted > 0;
    }

    public List<Notification> notificationsForEpisode(UUID episodeId) {
        return jdbc.sql(NOTIFICATION_SELECT + " WHERE episode_id = :e ORDER BY created_at, id")
                .param("e", episodeId)
                .query(HandoffRepository::mapNotification).list();
    }

    /** Failed staff notifications of a clinic, oldest first, for manual follow-up. */
    public List<Notification> findFailed(UUID clinicId, int limit) {
        return jdbc.sql(NOTIFICATION_SELECT + """
                         WHERE clinic_id = :c AND status = 'FAILED'
                         ORDER BY created_at, id LIMIT :limit
                        """)
                .param("c", clinicId).param("limit", Math.max(1, limit))
                .query(HandoffRepository::mapNotification).list();
    }

    /**
     * Claims up to {@code limit} due notifications for dispatch, oldest
     * first: QUEUED rows whose retry time has arrived, plus SENDING rows
     * whose claim is stale (a dispatcher died mid-send). Each claim is a
     * conditional update that increments attempts, so concurrent
     * dispatchers (the after-commit trigger racing the scheduled poll) can
     * never claim — and therefore never send — the same row twice.
     * Notifications of CLOSED episodes are not claimed; the caller marks
     * them skipped via {@link #skipStaleQueuedNotifications}.
     */
    public List<DueNotification> claimDue(Instant now, Instant staleBefore, int limit) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(staleBefore, "staleBefore");
        if (limit <= 0) {
            return List.of();
        }
        List<UUID> candidates = jdbc.sql("""
                        SELECT n.id FROM t_handoff_notifications n
                        JOIN t_handoff_episodes e ON e.id = n.episode_id
                        WHERE (e.status = 'OPEN'
                               OR (e.status = 'ACKNOWLEDGED' AND n.kind = 'INITIAL'))
                          AND ((n.status = 'QUEUED' AND n.next_attempt_at <= :now)
                               OR (n.status = 'SENDING' AND n.claimed_at <= :stale))
                        ORDER BY n.created_at, n.id
                        LIMIT :limit
                        """)
                .param("now", Timestamp.from(now))
                .param("stale", Timestamp.from(staleBefore))
                .param("limit", limit)
                .query(UUID.class).list();
        List<DueNotification> claimed = new ArrayList<>();
        for (UUID id : candidates) {
            int updated = jdbc.sql("""
                            UPDATE t_handoff_notifications
                            SET status = 'SENDING', attempts = attempts + 1,
                                claimed_at = :now, updated_at = NOW()
                            WHERE id = :id
                              AND ((status = 'QUEUED' AND next_attempt_at <= :now)
                                   OR (status = 'SENDING' AND claimed_at <= :stale))
                            """)
                    .param("id", id)
                    .param("now", Timestamp.from(now))
                    .param("stale", Timestamp.from(staleBefore))
                    .update();
            if (updated > 0) {
                findDue(id).ifPresent(claimed::add);
            }
        }
        return claimed;
    }

    private Optional<DueNotification> findDue(UUID notificationId) {
        Optional<Notification> notification = jdbc.sql(NOTIFICATION_SELECT + " WHERE id = :id")
                .param("id", notificationId)
                .query(HandoffRepository::mapNotification).optional();
        if (notification.isEmpty()) {
            return Optional.empty();
        }
        return jdbc.sql(EPISODE_SELECT + " WHERE id = :id")
                .param("id", notification.get().episodeId())
                .query(HandoffRepository::mapEpisode).optional()
                .map(episode -> new DueNotification(notification.get(), episode));
    }

    /** Records successful dispatch. Only a claimed (SENDING) row can move to SENT. */
    public boolean markSent(UUID id, Instant sentAt) {
        return jdbc.sql("""
                        UPDATE t_handoff_notifications
                        SET status = 'SENT', sent_at = :at, last_error_code = NULL,
                            last_error_message = NULL, updated_at = NOW()
                        WHERE id = :id AND status = 'SENDING'
                        """)
                .param("id", id).param("at", Timestamp.from(sentAt)).update() > 0;
    }

    /** Puts a claimed row back in the queue for a later retry, recording why it failed. */
    public boolean markRetry(UUID id, Instant nextAttemptAt, String errorCode, String errorMessage) {
        return jdbc.sql("""
                        UPDATE t_handoff_notifications
                        SET status = 'QUEUED', next_attempt_at = :next, claimed_at = NULL,
                            last_error_code = :ec, last_error_message = :em, updated_at = NOW()
                        WHERE id = :id AND status = 'SENDING'
                        """)
                .param("id", id).param("next", Timestamp.from(nextAttemptAt))
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update() > 0;
    }

    /** Terminal failure: no more automatic retries; stays queryable for manual follow-up. */
    public boolean markFailed(UUID id, String errorCode, String errorMessage) {
        return jdbc.sql("""
                        UPDATE t_handoff_notifications
                        SET status = 'FAILED', claimed_at = NULL,
                            last_error_code = :ec, last_error_message = :em, updated_at = NOW()
                        WHERE id = :id AND status IN ('SENDING', 'QUEUED')
                        """)
                .param("id", id)
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update() > 0;
    }

    /**
     * Terminally fails queued notifications that must no longer be sent:
     * the episode already closed (patient left handoff before dispatch,
     * {@code EPISODE_CLOSED}) or staff already acknowledged it so a queued
     * escalation would be spam ({@code EPISODE_ACKNOWLEDGED}). Recorded
     * instead of arriving as a stale staff alert; the episode row shows
     * why, so these are not delivery failures to chase. An acknowledged
     * episode's INITIAL alert still dispatches (staff may have acknowledged
     * from the admin list before the WhatsApp alert landed).
     */
    public int skipStaleQueuedNotifications() {
        int closed = jdbc.sql("""
                        UPDATE t_handoff_notifications
                        SET status = 'FAILED', claimed_at = NULL,
                            last_error_code = 'EPISODE_CLOSED',
                            last_error_message = 'Handoff episode closed before dispatch; alert not sent',
                            updated_at = NOW()
                        WHERE status = 'QUEUED'
                          AND episode_id IN (
                              SELECT id FROM t_handoff_episodes WHERE status = 'CLOSED')
                        """)
                .update();
        int acknowledged = jdbc.sql("""
                        UPDATE t_handoff_notifications
                        SET status = 'FAILED', claimed_at = NULL,
                            last_error_code = 'EPISODE_ACKNOWLEDGED',
                            last_error_message = 'Staff acknowledged the episode before this escalation was sent',
                            updated_at = NOW()
                        WHERE status = 'QUEUED' AND kind = 'ESCALATION'
                          AND episode_id IN (
                              SELECT id FROM t_handoff_episodes WHERE status = 'ACKNOWLEDGED')
                        """)
                .update();
        return closed + acknowledged;
    }

    // ------------------------------------------------------------ escalation

    /** OPEN episodes whose re-notify time has arrived, oldest first. */
    public List<Episode> findEscalationDue(Instant now, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbc.sql(EPISODE_SELECT + """
                         WHERE status = 'OPEN' AND next_escalation_at IS NOT NULL
                           AND next_escalation_at <= :now
                         ORDER BY next_escalation_at, opened_at, id
                         LIMIT :limit
                        """)
                .param("now", Timestamp.from(now)).param("limit", limit)
                .query(HandoffRepository::mapEpisode).list();
    }

    /**
     * Atomically claims one escalation round for an episode: increments the
     * escalation count and pushes the next re-notify time out by the
     * clinic's configured delay, only while the episode is still OPEN and
     * still due. Returns the new escalation number, or empty when another
     * scheduler claimed the round first (or staff acknowledged meanwhile),
     * so two schedulers can never escalate the same round twice.
     */
    public Optional<Integer> claimEscalation(UUID episodeId, Instant now, Instant nextEscalationAt) {
        int updated = jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET escalation_count = escalation_count + 1,
                            next_escalation_at = :next, updated_at = NOW()
                        WHERE id = :id AND status = 'OPEN'
                          AND next_escalation_at IS NOT NULL AND next_escalation_at <= :now
                        """)
                .param("next", Timestamp.from(nextEscalationAt))
                .param("now", Timestamp.from(now)).param("id", episodeId)
                .update();
        if (updated == 0) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT escalation_count FROM t_handoff_episodes WHERE id = :id")
                .param("id", episodeId).query(Integer.class).optional();
    }

    /**
     * Claims an immediate escalation round regardless of the schedule (the
     * emergency-upgrade path), resetting the next scheduled re-notify.
     */
    public Optional<Integer> claimImmediateEscalation(UUID episodeId, Instant nextEscalationAt) {
        int updated = jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET escalation_count = escalation_count + 1,
                            next_escalation_at = :next, updated_at = NOW()
                        WHERE id = :id AND status = 'OPEN'
                        """)
                .param("next", Timestamp.from(nextEscalationAt)).param("id", episodeId)
                .update();
        if (updated == 0) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT escalation_count FROM t_handoff_episodes WHERE id = :id")
                .param("id", episodeId).query(Integer.class).optional();
    }

    /**
     * True when the staff number messaged this clinic within the last
     * 24 hours, i.e. Meta's customer-service window is open and a free-form
     * text alert may be sent; otherwise only an approved Utility template
     * may be used. Evidence is the inbound log for that exact number —
     * never assumed.
     */
    public boolean staffWindowOpen(UUID clinicId, String staffPhoneE164, Instant since) {
        Long count = jdbc.sql("""
                        SELECT COUNT(*) FROM t_inbound_messages
                        WHERE clinic_id = :c AND from_phone = :phone AND received_at > :since
                        """)
                .param("c", clinicId).param("phone", staffPhoneE164)
                .param("since", Timestamp.from(since))
                .query(Long.class).single();
        return count != null && count > 0;
    }

    // ------------------------------------------------------------ staff queue / actions (issue #26)

    /**
     * The handoff queue for one clinic: only sessions currently in
     * {@code HUMAN_HANDOFF}, oldest waiting first (episode opened-at, or
     * the session's last state change for a legacy session with no live
     * episode). An emergency episode whose session never entered handoff
     * is not queued here — it stays on the episode list.
     */
    public List<QueueEntry> queue(UUID clinicId, int limit) {
        return jdbc.sql(QUEUE_SELECT + """
                         WHERE s.clinic_id = :c AND s.state = 'HUMAN_HANDOFF'
                         ORDER BY COALESCE(e.opened_at, s.updated_at) ASC, s.id ASC
                         LIMIT :limit
                        """)
                .param("c", clinicId).param("limit", Math.max(1, limit))
                .query(HandoffRepository::mapQueueEntry).list();
    }

    /** One queue row by session id; empty when the session is not in handoff. */
    public Optional<QueueEntry> queueEntry(UUID clinicId, UUID sessionId) {
        return jdbc.sql(QUEUE_SELECT + """
                         WHERE s.clinic_id = :c AND s.id = :session AND s.state = 'HUMAN_HANDOFF'
                        """)
                .param("c", clinicId).param("session", sessionId)
                .query(HandoffRepository::mapQueueEntry).optional();
    }

    /**
     * The live episode staff actions attach to: OPEN preferred over
     * ACKNOWLEDGED, newest first within each. Empty for a legacy handoff
     * session with no episode.
     */
    public Optional<Episode> findLiveEpisode(UUID clinicId, String patientPhone) {
        return jdbc.sql(EPISODE_SELECT + """
                         WHERE clinic_id = :c AND patient_phone = :phone
                           AND status IN ('OPEN', 'ACKNOWLEDGED')
                         ORDER BY CASE status WHEN 'OPEN' THEN 0 ELSE 1 END, opened_at DESC, id
                         LIMIT 1
                        """)
                .param("c", clinicId).param("phone", patientPhone)
                .query(HandoffRepository::mapEpisode).optional();
    }

    /**
     * Staff takeover of an episode: acknowledges it (stopping escalation)
     * and records the latest taker, so a shift handover updates who owns
     * the chat. Returns false when the episode is already closed.
     */
    public boolean markTakenOver(UUID episodeId, String actor, Instant now) {
        return jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET status = 'ACKNOWLEDGED', acknowledged_at = :now,
                            acknowledged_by = :by, next_escalation_at = NULL, updated_at = NOW()
                        WHERE id = :id AND status IN ('OPEN', 'ACKNOWLEDGED')
                        """)
                .param("now", Timestamp.from(now))
                .param("by", cut(actor, 150))
                .param("id", episodeId)
                .update() > 0;
    }

    /** Inserts one audit row; the caller supplies the id so it can be returned. */
    public void insertStaffAction(UUID id, UUID clinicId, UUID sessionId, UUID episodeId,
                                  String patientPhone, StaffActionKind action, String actor,
                                  String idempotencyKey, String outboundIdempotencyKey,
                                  StaffActionStatus status, String messageText, Instant now) {
        jdbc.sql("""
                        INSERT INTO t_handoff_staff_actions
                            (id, clinic_id, session_id, episode_id, patient_phone, action, actor,
                             idempotency_key, outbound_idempotency_key, status, message_text,
                             created_at, updated_at)
                        VALUES (:id, :c, :session, CAST(:episode AS uuid), :phone, :action, :actor,
                                :key, :outKey, :status, :text, :now, :now)
                        """)
                .param("id", id).param("c", clinicId).param("session", sessionId)
                .param("episode", episodeId == null ? null : episodeId.toString(), Types.VARCHAR)
                .param("phone", patientPhone).param("action", action.name())
                .param("actor", cut(actor, 150))
                .param("key", idempotencyKey, Types.VARCHAR)
                .param("outKey", outboundIdempotencyKey, Types.VARCHAR)
                .param("status", status.name())
                .param("text", messageText, Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** The audit row a client Idempotency-Key already created, if any. */
    public Optional<StaffAction> findStaffAction(UUID clinicId, UUID sessionId,
                                                 StaffActionKind action, String idempotencyKey) {
        return jdbc.sql(STAFF_ACTION_SELECT + """
                         WHERE clinic_id = :c AND session_id = :session
                           AND action = :action AND idempotency_key = :key
                        """)
                .param("c", clinicId).param("session", sessionId)
                .param("action", action.name()).param("key", idempotencyKey)
                .query(HandoffRepository::mapStaffAction).optional();
    }

    public Optional<StaffAction> findStaffActionById(UUID id) {
        return jdbc.sql(STAFF_ACTION_SELECT + " WHERE id = :id")
                .param("id", id)
                .query(HandoffRepository::mapStaffAction).optional();
    }

    /** Chronological audit trail for one session (staff view). */
    public List<StaffAction> staffActionsForSession(UUID clinicId, UUID sessionId) {
        return jdbc.sql(STAFF_ACTION_SELECT + """
                         WHERE clinic_id = :c AND session_id = :session
                         ORDER BY seq
                        """)
                .param("c", clinicId).param("session", sessionId)
                .query(HandoffRepository::mapStaffAction).list();
    }

    /** Chronological audit trail for one episode (episode detail view). */
    public List<StaffAction> staffActionsForEpisode(UUID episodeId) {
        return jdbc.sql(STAFF_ACTION_SELECT + " WHERE episode_id = :e ORDER BY seq")
                .param("e", episodeId)
                .query(HandoffRepository::mapStaffAction).list();
    }

    /**
     * Claims a reply/return audit row for a (re)send: a FAILED row, or a
     * PENDING row stale since before {@code staleBefore} (the sender died
     * mid-send). The conditional update makes the claim atomic, so two
     * staff retrying the same key produce exactly one sender; the derived
     * outbound idempotency key is the second line of defence.
     */
    public boolean claimStaffActionRetry(UUID id, Instant staleBefore, Instant now) {
        return jdbc.sql("""
                        UPDATE t_handoff_staff_actions
                        SET status = 'PENDING', error_code = NULL, error_message = NULL,
                            completed_at = NULL, updated_at = :now
                        WHERE id = :id
                          AND (status = 'FAILED'
                               OR (status = 'PENDING' AND updated_at <= :stale))
                        """)
                .param("id", id).param("now", Timestamp.from(now))
                .param("stale", Timestamp.from(staleBefore))
                .update() > 0;
    }

    /** Records the send outcome of a reply/return audit row. */
    public void completeStaffAction(UUID id, StaffActionStatus status, UUID outboundMessageId,
                                    String errorCode, String errorMessage, Instant now) {
        jdbc.sql("""
                        UPDATE t_handoff_staff_actions
                        SET status = :status,
                            outbound_message_id = CAST(:outbound AS uuid),
                            error_code = :ec, error_message = :em,
                            completed_at = :now, updated_at = :now
                        WHERE id = :id
                        """)
                .param("status", status.name())
                .param("outbound", outboundMessageId == null ? null : outboundMessageId.toString(),
                        Types.VARCHAR)
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .param("now", Timestamp.from(now)).param("id", id)
                .update();
    }

    // ------------------------------------------------------------ mapping

    private static final String CONTACT_SELECT = """
            SELECT id, clinic_id, label, phone_e164, is_active, created_at, updated_at
            FROM t_clinic_notification_contacts
            """;

    private static final String EPISODE_SELECT = """
            SELECT id, clinic_id, patient_id, patient_phone, patient_name, reason,
                   last_message_summary, active_appointment_id, appointment_summary, status,
                   opened_at, last_patient_message_at, escalation_count, next_escalation_at,
                   acknowledged_at, acknowledged_by, closed_at, close_reason,
                   created_at, updated_at
            FROM t_handoff_episodes
            """;

    private static final String NOTIFICATION_SELECT = """
            SELECT id, episode_id, clinic_id, staff_contact_id, recipient_phone, kind,
                   escalation_number, idempotency_key, status, attempts, next_attempt_at,
                   claimed_at, sent_at, last_error_code, last_error_message,
                   created_at, updated_at
            FROM t_handoff_notifications
            """;

    private static final String QUEUE_SELECT = """
            SELECT s.id AS session_id, s.clinic_id, s.patient_phone, s.version AS session_version,
                   s.updated_at AS session_updated_at, s.last_inbound_at,
                   p.id AS patient_id, p.full_name AS patient_name,
                   e.id AS episode_id, e.status AS episode_status, e.reason, e.patient_name AS episode_patient_name, e.patient_id AS episode_patient_id,
                   e.opened_at, e.last_message_summary, e.last_patient_message_at,
                   e.active_appointment_id, e.appointment_summary,
                   e.acknowledged_at, e.acknowledged_by, e.escalation_count,
                   (SELECT i.text_body FROM t_inbound_messages i
                     WHERE i.clinic_id = s.clinic_id AND i.from_phone = s.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_text,
                   (SELECT i.msg_type FROM t_inbound_messages i
                     WHERE i.clinic_id = s.clinic_id AND i.from_phone = s.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_type,
                   (SELECT i.received_at FROM t_inbound_messages i
                     WHERE i.clinic_id = s.clinic_id AND i.from_phone = s.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_received_at
            FROM t_chat_sessions s
            LEFT JOIN t_patient_master p
                   ON p.clinic_id = s.clinic_id AND p.phone_e164 = s.patient_phone
            LEFT JOIN t_handoff_episodes e ON e.id = (
                   SELECT e2.id FROM t_handoff_episodes e2
                   WHERE e2.clinic_id = s.clinic_id AND e2.patient_phone = s.patient_phone
                     AND e2.status IN ('OPEN', 'ACKNOWLEDGED')
                   ORDER BY CASE e2.status WHEN 'OPEN' THEN 0 ELSE 1 END, e2.opened_at DESC, e2.id
                   LIMIT 1)
            """;

    private static final String STAFF_ACTION_SELECT = """
            SELECT id, clinic_id, session_id, episode_id, patient_phone, action, actor,
                   idempotency_key, outbound_idempotency_key, outbound_message_id, status,
                   message_text, error_code, error_message, created_at, updated_at, completed_at
            FROM t_handoff_staff_actions
            """;

    private static QueueEntry mapQueueEntry(ResultSet rs, int rowNum) throws SQLException {
        Instant openedAt = instant(rs.getTimestamp("opened_at"));
        Instant sessionUpdatedAt = instant(rs.getTimestamp("session_updated_at"));
        Instant lastInboundAt = instant(rs.getTimestamp("last_inbound_received_at"));
        if (lastInboundAt == null) {
            lastInboundAt = instant(rs.getTimestamp("last_inbound_at"));
        }
        String lastInboundText = rs.getString("last_inbound_text");
        String lastInboundType = rs.getString("last_inbound_type");
        String lastMessage = lastInboundText != null && !lastInboundText.isBlank()
                ? lastInboundText
                : rs.getString("last_message_summary");
        if ((lastMessage == null || lastMessage.isBlank()) && lastInboundType != null) {
            lastMessage = "Unsupported media: " + lastInboundType;
        }
        String episodeStatus = rs.getString("episode_status");
        String reason = rs.getString("reason");
        return new QueueEntry(
                rs.getObject("session_id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("patient_id", UUID.class) != null
                        ? rs.getObject("patient_id", UUID.class)
                        : rs.getObject("episode_patient_id", UUID.class),
                rs.getString("patient_name") != null
                        ? rs.getString("patient_name") : rs.getString("episode_patient_name"),
                rs.getString("patient_phone"),
                rs.getObject("episode_id", UUID.class),
                episodeStatus == null ? null : EpisodeStatus.valueOf(episodeStatus),
                reason == null ? null : Reason.valueOf(reason),
                openedAt != null ? openedAt : sessionUpdatedAt,
                lastMessage,
                lastInboundType,
                instant(rs.getTimestamp("last_patient_message_at")),
                lastInboundAt,
                rs.getObject("active_appointment_id", UUID.class),
                rs.getString("appointment_summary"),
                instant(rs.getTimestamp("acknowledged_at")),
                rs.getString("acknowledged_by"),
                rs.getInt("escalation_count"),
                rs.getLong("session_version"),
                sessionUpdatedAt);
    }

    private static StaffAction mapStaffAction(ResultSet rs, int rowNum) throws SQLException {
        return new StaffAction(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getObject("episode_id", UUID.class),
                rs.getString("patient_phone"),
                StaffActionKind.valueOf(rs.getString("action")),
                rs.getString("actor"),
                rs.getString("idempotency_key"),
                rs.getString("outbound_idempotency_key"),
                rs.getObject("outbound_message_id", UUID.class),
                StaffActionStatus.valueOf(rs.getString("status")),
                rs.getString("message_text"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")),
                instant(rs.getTimestamp("completed_at")));
    }

    private static StaffContact mapContact(ResultSet rs, int rowNum) throws SQLException {
        return new StaffContact(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getString("label"),
                rs.getString("phone_e164"),
                rs.getBoolean("is_active"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Episode mapEpisode(ResultSet rs, int rowNum) throws SQLException {
        return new Episode(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("patient_id", UUID.class),
                rs.getString("patient_phone"),
                rs.getString("patient_name"),
                Reason.valueOf(rs.getString("reason")),
                rs.getString("last_message_summary"),
                rs.getObject("active_appointment_id", UUID.class),
                rs.getString("appointment_summary"),
                EpisodeStatus.valueOf(rs.getString("status")),
                instant(rs.getTimestamp("opened_at")),
                instant(rs.getTimestamp("last_patient_message_at")),
                rs.getInt("escalation_count"),
                instant(rs.getTimestamp("next_escalation_at")),
                instant(rs.getTimestamp("acknowledged_at")),
                rs.getString("acknowledged_by"),
                instant(rs.getTimestamp("closed_at")),
                rs.getString("close_reason"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Notification mapNotification(ResultSet rs, int rowNum) throws SQLException {
        return new Notification(
                rs.getObject("id", UUID.class),
                rs.getObject("episode_id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("staff_contact_id", UUID.class),
                rs.getString("recipient_phone"),
                NotificationKind.valueOf(rs.getString("kind")),
                rs.getInt("escalation_number"),
                rs.getString("idempotency_key"),
                NotificationStatus.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                instant(rs.getTimestamp("next_attempt_at")),
                instant(rs.getTimestamp("claimed_at")),
                instant(rs.getTimestamp("sent_at")),
                rs.getString("last_error_code"),
                rs.getString("last_error_message"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
