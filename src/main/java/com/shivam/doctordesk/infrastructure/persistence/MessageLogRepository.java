package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.shivam.doctordesk.whatsapp.inbound.InboundMessage;

@Repository
public class MessageLogRepository {

    private final JdbcClient jdbc;

    public MessageLogRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** false means this wamid was already received (Meta retry); do not process it again. */
    public boolean insertInbound(UUID clinicId, InboundMessage m) {
        int n = jdbc.sql("""
                        INSERT INTO t_inbound_messages (clinic_id, wamid, from_phone, msg_type, text_body, interactive_id)
                        VALUES (:c, :w, :p, :t, :b, :i)
                        ON CONFLICT (wamid) DO NOTHING
                        """)
                .param("c", clinicId)
                .param("w", m.wamid())
                .param("p", m.fromPhone())
                .param("t", m.msgType())
                .param("b", cut(m.text(), 1000))
                .param("i", cut(m.replyId(), 100))
                .update();
        return n > 0;
    }

    /**
     * Claims the outbound row for one send attempt. Optional.empty() means a
     * non-failed message already exists with this idempotency key, so the
     * caller must not send again. A previous attempt that FAILED is
     * reclaimed (back to PENDING, error cleared) and its id returned, so a
     * dispatch retry (issue #16) really re-sends instead of being blocked
     * forever by its own earlier failure. The conditional update makes the
     * reclaim atomic: two racing retries produce exactly one sender.
     */
    public Optional<UUID> insertOutboundPending(UUID clinicId, UUID appointmentId, String toPhone,
                                                String messageType, String idempotencyKey, String payloadJson) {
        Optional<UUID> inserted = jdbc.sql("""
                        INSERT INTO t_outbound_messages
                            (clinic_id, appointment_id, to_phone, message_type, idempotency_key, payload_json)
                        VALUES (:c, CAST(:a AS uuid), :to, :t, :k, CAST(:p AS jsonb))
                        ON CONFLICT (clinic_id, idempotency_key) DO NOTHING
                        RETURNING id
                        """)
                .param("c", clinicId)
                .param("a", appointmentId == null ? null : appointmentId.toString())
                .param("to", toPhone)
                .param("t", messageType)
                .param("k", idempotencyKey)
                .param("p", payloadJson)
                .query(UUID.class)
                .optional();
        if (inserted.isPresent()) {
            return inserted;
        }
        int reclaimed = jdbc.sql("""
                        UPDATE t_outbound_messages
                        SET status = 'PENDING', error_code = NULL, error_message = NULL,
                            payload_json = CAST(:p AS jsonb), updated_at = NOW()
                        WHERE clinic_id = :c AND idempotency_key = :k AND status = 'FAILED'
                        """)
                .param("c", clinicId)
                .param("k", idempotencyKey)
                .param("p", payloadJson)
                .update();
        if (reclaimed == 0) {
            return Optional.empty();
        }
        return jdbc.sql("""
                        SELECT id FROM t_outbound_messages
                        WHERE clinic_id = :c AND idempotency_key = :k
                        """)
                .param("c", clinicId)
                .param("k", idempotencyKey)
                .query(UUID.class)
                .optional();
    }

    public void markSent(UUID id, String wamid) {
        jdbc.sql("""
                        UPDATE t_outbound_messages
                        SET wamid = :w, status = 'SENT', updated_at = NOW()
                        WHERE id = :id AND status = 'PENDING'
                        """)
                .param("w", wamid)
                .param("id", id)
                .update();
    }

    public void markFailed(UUID id, String errorCode, String errorMessage) {
        jdbc.sql("""
                        UPDATE t_outbound_messages
                        SET status = 'FAILED', error_code = :ec, error_message = :em, updated_at = NOW()
                        WHERE id = :id
                        """)
                .param("ec", cut(errorCode, 50))
                .param("em", cut(errorMessage, 1000))
                .param("id", id)
                .update();
    }

    /**
     * Update from the Meta status webhook. Statuses do not move backward (for example, ignore late DELIVERED after READ).
     * status: SENT / DELIVERED / READ / FAILED
     */
    public void applyStatus(String wamid, String status, String errorCode, String errorMessage) {
        int rank = switch (status) {
            case "SENT" -> 1;
            case "DELIVERED" -> 2;
            case "READ" -> 3;
            case "FAILED" -> 4;
            default -> -1;
        };
        if (rank < 0) {
            return;
        }
        jdbc.sql("""
                        UPDATE t_outbound_messages
                        SET status = :s, error_code = :ec, error_message = :em, updated_at = NOW()
                        WHERE wamid = :w
                          AND CASE status WHEN 'PENDING' THEN 0 WHEN 'SENT' THEN 1
                                          WHEN 'DELIVERED' THEN 2 WHEN 'READ' THEN 3 ELSE 4 END < :rank
                        """)
                .param("s", status)
                .param("ec", cut(errorCode, 50))
                .param("em", cut(errorMessage, 1000))
                .param("w", wamid)
                .param("rank", rank)
                .update();
    }

    /** One outbound row as staff actions report it (issue #26). */
    public record OutboundRecord(UUID id, String messageType, String status, String wamid,
                                 String errorCode, String errorMessage,
                                 Instant createdAt, Instant updatedAt) {
    }

    /** The outbound row for one idempotency key, if a send was ever recorded. */
    public Optional<OutboundRecord> findOutbound(UUID clinicId, String idempotencyKey) {
        return jdbc.sql("""
                        SELECT id, message_type, status, wamid, error_code, error_message,
                               created_at, updated_at
                        FROM t_outbound_messages
                        WHERE clinic_id = :c AND idempotency_key = :k
                        """)
                .param("c", clinicId).param("k", idempotencyKey)
                .query((rs, i) -> new OutboundRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("message_type"),
                        rs.getString("status"),
                        rs.getString("wamid"),
                        rs.getString("error_code"),
                        rs.getString("error_message"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant()))
                .optional();
    }

    /**
     * When this number last messaged the clinic, from the inbound log —
     * the evidence for Meta's 24-hour customer-service window (issue #26;
     * same rule as the staff-alert window in issue #25, never assumed).
     */
    public Optional<Instant> latestInboundAt(UUID clinicId, String phone) {
        return jdbc.sql("""
                        SELECT MAX(received_at) AS latest FROM t_inbound_messages
                        WHERE clinic_id = :c AND from_phone = :phone
                        """)
                .param("c", clinicId).param("phone", phone)
                .query(Timestamp.class)
                .optional()
                .map(Timestamp::toInstant);
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
