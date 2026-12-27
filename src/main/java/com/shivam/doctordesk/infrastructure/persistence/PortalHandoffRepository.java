package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;

/**
 * Persistence for the clinic-portal handoff inbox (issue #37): the
 * episode-backed inbox list (WAITING / IN_PROGRESS / RESOLVED), the
 * inbound + outbound conversation history, and per-user read markers
 * behind the unread count (migration V18).
 *
 * <p>An inbox item is one {@code t_handoff_episodes} row — the stable
 * identity of one handoff — joined with the patient's current chat
 * session (for reply/resolve through the issue #26 staff service), the
 * patient row, the latest inbound/outbound messages, and the calling
 * user's read marker. Every query is clinic-scoped: another clinic's
 * episode id simply does not exist here (404 upstream, never 403, so
 * ids are not confirmable across tenants).
 *
 * <p>Unread means inbound patient messages the calling user has not
 * seen: received after their read marker, or — before they ever opened
 * the thread — since just before the episode opened (the triggering
 * message is logged moments before the episode row, so the baseline is
 * opened-at minus five minutes; a couple of pre-handoff context
 * messages counting as unread is correct for an inbox). Opening the
 * thread (or replying/resolving) advances the marker, so the next
 * patient message is exactly the unread increment.
 */
@Repository
public class PortalHandoffRepository {

    /** Portal inbox status, mapped from the episode lifecycle. */
    public enum InboxStatus {
        /** Episode OPEN: nobody has taken the chat yet. */
        WAITING,
        /** Episode ACKNOWLEDGED: a staff member owns the chat. */
        IN_PROGRESS,
        /** Episode CLOSED: returned to bot / left / timed out. */
        RESOLVED;

        public EpisodeStatus episodeStatus() {
            return switch (this) {
                case WAITING -> EpisodeStatus.OPEN;
                case IN_PROGRESS -> EpisodeStatus.ACKNOWLEDGED;
                case RESOLVED -> EpisodeStatus.CLOSED;
            };
        }

        public static InboxStatus from(EpisodeStatus status) {
            return switch (status) {
                case OPEN -> WAITING;
                case ACKNOWLEDGED -> IN_PROGRESS;
                case CLOSED -> RESOLVED;
            };
        }
    }

    /** One inbox row: episode + session + patient + last messages + unread. */
    public record InboxRow(UUID episodeId, UUID clinicId, UUID patientId, String patientName,
                           String patientPhone, Reason reason, EpisodeStatus episodeStatus,
                           Instant openedAt, Instant lastPatientMessageAt, int escalationCount,
                           UUID activeAppointmentId, String appointmentSummary,
                           Instant acknowledgedAt, String acknowledgedBy,
                           Instant closedAt, String closeReason,
                           Instant episodeUpdatedAt,
                           UUID sessionId, String sessionState, long sessionVersion,
                           String lastInboundText, String lastInboundType,
                           String lastInboundInteractiveId, Instant lastInboundAt,
                           String lastOutboundType, String lastOutboundStatus,
                           String lastOutboundPayloadJson, Instant lastOutboundAt,
                           String lastOutboundStaffText,
                           long unreadCount) {

        public InboxStatus status() {
            return InboxStatus.from(episodeStatus);
        }
    }

    /** Tab counts for the inbox, one clinic. */
    public record Counts(long waiting, long inProgress, long resolved) {
    }

    /** One inbound patient message from the log. */
    public record InboundRow(UUID id, String wamid, String msgType, String textBody,
                             String interactiveId, Instant receivedAt) {
    }

    /**
     * One outbound message from the log. {@code staffActor}/{@code staffText}
     * are set when a staff action (issue #26) sent it — the exact text
     * staff wrote, preferred over the wire payload (template parameters
     * are flattened/truncated copies).
     */
    public record OutboundRow(UUID id, String messageType, String status, String wamid,
                              String payloadJson, String errorCode,
                              Instant createdAt, Instant updatedAt,
                              String staffActor, String staffAction, String staffText) {
    }

    private final JdbcClient jdbc;

    public PortalHandoffRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inbox list for one clinic, optionally filtered by portal status.
     * Live items come first, oldest waiting first (reception clears the
     * queue top-down); resolved items follow, most recently resolved
     * first. {@code userId} scopes the unread count to the caller.
     */
    public List<InboxRow> list(UUID clinicId, UUID userId, InboxStatus status, int limit) {
        String sql = INBOX_SELECT + " WHERE e.clinic_id = :c"
                + (status == null ? "" : " AND e.status = :status")
                + """
                         ORDER BY CASE WHEN e.status = 'CLOSED' THEN 1 ELSE 0 END,
                                  CASE WHEN e.status = 'CLOSED' THEN e.closed_at END DESC,
                                  e.opened_at ASC, e.id ASC
                         LIMIT :limit
                        """;
        var query = jdbc.sql(sql)
                .param("c", clinicId).param("user", userId)
                .param("limit", Math.max(1, limit));
        if (status != null) {
            query = query.param("status", status.episodeStatus().name());
        }
        return query.query(PortalHandoffRepository::mapInboxRow).list();
    }

    /** One inbox item by episode id; empty for another clinic's id. */
    public Optional<InboxRow> find(UUID clinicId, UUID userId, UUID episodeId) {
        return jdbc.sql(INBOX_SELECT + " WHERE e.clinic_id = :c AND e.id = :id")
                .param("c", clinicId).param("user", userId).param("id", episodeId)
                .query(PortalHandoffRepository::mapInboxRow).optional();
    }

    /** WAITING / IN_PROGRESS / RESOLVED counts for the inbox tabs. */
    public Counts counts(UUID clinicId) {
        return jdbc.sql("""
                        SELECT
                          COALESCE(SUM(CASE WHEN status = 'OPEN' THEN 1 ELSE 0 END), 0) AS waiting,
                          COALESCE(SUM(CASE WHEN status = 'ACKNOWLEDGED' THEN 1 ELSE 0 END), 0) AS in_progress,
                          COALESCE(SUM(CASE WHEN status = 'CLOSED' THEN 1 ELSE 0 END), 0) AS resolved
                        FROM t_handoff_episodes WHERE clinic_id = :c
                        """)
                .param("c", clinicId)
                .query((rs, i) -> new Counts(rs.getLong("waiting"),
                        rs.getLong("in_progress"), rs.getLong("resolved")))
                .single();
    }

    /** Latest inbound messages for the patient, newest first (history page). */
    public List<InboundRow> inboundHistory(UUID clinicId, String patientPhone, int limit) {
        return jdbc.sql("""
                        SELECT id, wamid, msg_type, text_body, interactive_id, received_at
                        FROM t_inbound_messages
                        WHERE clinic_id = :c AND from_phone = :phone
                        ORDER BY received_at DESC, id DESC
                        LIMIT :limit
                        """)
                .param("c", clinicId).param("phone", patientPhone)
                .param("limit", Math.max(1, limit))
                .query((rs, i) -> new InboundRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("wamid"),
                        rs.getString("msg_type"),
                        rs.getString("text_body"),
                        rs.getString("interactive_id"),
                        instant(rs.getTimestamp("received_at"))))
                .list();
    }

    /**
     * Latest outbound messages to the patient, newest first, with the
     * sending staff action joined when there is one. Staff-alert
     * notifications go to staff numbers, not the patient, so they never
     * appear in the patient's thread.
     */
    public List<OutboundRow> outboundHistory(UUID clinicId, String patientPhone, int limit) {
        return jdbc.sql("""
                        SELECT o.id, o.message_type, o.status, o.wamid,
                               CAST(o.payload_json AS text) AS payload_json,
                               o.error_code, o.created_at, o.updated_at,
                               a.actor AS staff_actor, a.action AS staff_action,
                               a.message_text AS staff_text
                        FROM t_outbound_messages o
                        LEFT JOIN t_handoff_staff_actions a ON a.outbound_message_id = o.id
                        WHERE o.clinic_id = :c AND o.to_phone = :phone
                        ORDER BY o.created_at DESC, o.id DESC
                        LIMIT :limit
                        """)
                .param("c", clinicId).param("phone", patientPhone)
                .param("limit", Math.max(1, limit))
                .query((rs, i) -> new OutboundRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("message_type"),
                        rs.getString("status"),
                        rs.getString("wamid"),
                        rs.getString("payload_json"),
                        rs.getString("error_code"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at")),
                        rs.getString("staff_actor"),
                        rs.getString("staff_action"),
                        rs.getString("staff_text")))
                .list();
    }

    /**
     * Advances the caller's read marker for one episode to {@code at}
     * (never backwards). Update-then-insert keeps the SQL portable;
     * a racing first read by the same user loses the insert to the
     * primary key and falls back to the update.
     */
    public void markRead(UUID clinicId, UUID episodeId, UUID userId, Instant at) {
        if (updateReadMarker(episodeId, userId, at) > 0) {
            return;
        }
        try {
            jdbc.sql("""
                            INSERT INTO t_handoff_read_markers
                                (episode_id, clinic_id, user_id, last_read_at, created_at, updated_at)
                            VALUES (:episode, :c, :user, :at, :at, :at)
                            """)
                    .param("episode", episodeId).param("c", clinicId).param("user", userId)
                    .param("at", Timestamp.from(at))
                    .update();
        } catch (DataIntegrityViolationException racingFirstRead) {
            updateReadMarker(episodeId, userId, at);
        }
    }

    private int updateReadMarker(UUID episodeId, UUID userId, Instant at) {
        return jdbc.sql("""
                        UPDATE t_handoff_read_markers
                        SET last_read_at = CASE WHEN last_read_at < :at THEN :at ELSE last_read_at END,
                            updated_at = :at
                        WHERE episode_id = :episode AND user_id = :user
                        """)
                .param("at", Timestamp.from(at))
                .param("episode", episodeId).param("user", userId)
                .update();
    }

    /**
     * Closes one live episode without touching the chat session (the
     * portal resolve of an alert-only episode, e.g. an emergency alert
     * whose session never entered handoff, or a superseded episode
     * while a newer handoff is live). Conditional on the episode still
     * being live, so exactly one resolver wins. Returns false when it
     * was already closed.
     */
    public boolean closeEpisode(UUID clinicId, UUID episodeId, String closeReason, Instant now) {
        return jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET status = 'CLOSED', closed_at = :now, close_reason = :reason,
                            next_escalation_at = NULL, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id AND status IN ('OPEN', 'ACKNOWLEDGED')
                        """)
                .param("now", Timestamp.from(now))
                .param("reason", closeReason, Types.VARCHAR)
                .param("c", clinicId).param("id", episodeId)
                .update() > 0;
    }

    // ------------------------------------------------------------ mapping

    private static final String INBOX_SELECT = """
            SELECT e.id AS episode_id, e.clinic_id, e.patient_id,
                   COALESCE(p.full_name, e.patient_name) AS patient_name,
                   e.patient_phone, e.reason, e.status AS episode_status,
                   e.opened_at, e.last_patient_message_at, e.escalation_count,
                   e.active_appointment_id, e.appointment_summary,
                   e.acknowledged_at, e.acknowledged_by, e.closed_at, e.close_reason,
                   e.updated_at AS episode_updated_at,
                   s.id AS session_id, s.state AS session_state,
                   COALESCE(s.version, 0) AS session_version,
                   (SELECT i.text_body FROM t_inbound_messages i
                     WHERE i.clinic_id = e.clinic_id AND i.from_phone = e.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_text,
                   (SELECT i.msg_type FROM t_inbound_messages i
                     WHERE i.clinic_id = e.clinic_id AND i.from_phone = e.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_type,
                   (SELECT i.interactive_id FROM t_inbound_messages i
                     WHERE i.clinic_id = e.clinic_id AND i.from_phone = e.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_interactive_id,
                   (SELECT i.received_at FROM t_inbound_messages i
                     WHERE i.clinic_id = e.clinic_id AND i.from_phone = e.patient_phone
                     ORDER BY i.received_at DESC, i.id DESC LIMIT 1) AS last_inbound_at,
                   (SELECT o.message_type FROM t_outbound_messages o
                     WHERE o.clinic_id = e.clinic_id AND o.to_phone = e.patient_phone
                     ORDER BY o.created_at DESC, o.id DESC LIMIT 1) AS last_outbound_type,
                   (SELECT o.status FROM t_outbound_messages o
                     WHERE o.clinic_id = e.clinic_id AND o.to_phone = e.patient_phone
                     ORDER BY o.created_at DESC, o.id DESC LIMIT 1) AS last_outbound_status,
                   (SELECT CAST(o.payload_json AS text) FROM t_outbound_messages o
                     WHERE o.clinic_id = e.clinic_id AND o.to_phone = e.patient_phone
                     ORDER BY o.created_at DESC, o.id DESC LIMIT 1) AS last_outbound_payload,
                   (SELECT o.created_at FROM t_outbound_messages o
                     WHERE o.clinic_id = e.clinic_id AND o.to_phone = e.patient_phone
                     ORDER BY o.created_at DESC, o.id DESC LIMIT 1) AS last_outbound_at,
                   (SELECT a.message_text FROM t_handoff_staff_actions a
                     WHERE a.outbound_message_id = (
                           SELECT o2.id FROM t_outbound_messages o2
                           WHERE o2.clinic_id = e.clinic_id AND o2.to_phone = e.patient_phone
                           ORDER BY o2.created_at DESC, o2.id DESC LIMIT 1)) AS last_outbound_staff_text,
                   (SELECT COUNT(*) FROM t_inbound_messages i
                     WHERE i.clinic_id = e.clinic_id AND i.from_phone = e.patient_phone
                       AND i.received_at > COALESCE(
                             (SELECT r.last_read_at FROM t_handoff_read_markers r
                               WHERE r.episode_id = e.id AND r.user_id = :user),
                             e.opened_at - INTERVAL '5' MINUTE)) AS unread_count
            FROM t_handoff_episodes e
            LEFT JOIN t_patient_master p ON p.id = e.patient_id
            LEFT JOIN t_chat_sessions s
                   ON s.clinic_id = e.clinic_id AND s.patient_phone = e.patient_phone
            """;

    private static InboxRow mapInboxRow(ResultSet rs, int rowNum) throws SQLException {
        return new InboxRow(
                rs.getObject("episode_id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("patient_id", UUID.class),
                rs.getString("patient_name"),
                rs.getString("patient_phone"),
                Reason.valueOf(rs.getString("reason")),
                EpisodeStatus.valueOf(rs.getString("episode_status")),
                instant(rs.getTimestamp("opened_at")),
                instant(rs.getTimestamp("last_patient_message_at")),
                rs.getInt("escalation_count"),
                rs.getObject("active_appointment_id", UUID.class),
                rs.getString("appointment_summary"),
                instant(rs.getTimestamp("acknowledged_at")),
                rs.getString("acknowledged_by"),
                instant(rs.getTimestamp("closed_at")),
                rs.getString("close_reason"),
                instant(rs.getTimestamp("episode_updated_at")),
                rs.getObject("session_id", UUID.class),
                rs.getString("session_state"),
                rs.getLong("session_version"),
                rs.getString("last_inbound_text"),
                rs.getString("last_inbound_type"),
                rs.getString("last_inbound_interactive_id"),
                instant(rs.getTimestamp("last_inbound_at")),
                rs.getString("last_outbound_type"),
                rs.getString("last_outbound_status"),
                rs.getString("last_outbound_payload"),
                instant(rs.getTimestamp("last_outbound_at")),
                rs.getString("last_outbound_staff_text"),
                rs.getLong("unread_count"));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
