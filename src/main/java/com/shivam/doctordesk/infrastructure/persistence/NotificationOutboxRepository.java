package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;

/**
 * Persistence for {@code t_notification_outbox} (migration V7, issue #16):
 * the queue of doctor-unavailability patient notices between staff
 * confirmation and WhatsApp dispatch. Follows the existing JdbcClient +
 * record pattern; clinic tables have no JPA entities in this codebase.
 *
 * <p>Enqueue is idempotent on {@code idempotency_key}
 * ({@code unavail:<unavailabilityId>:<appointmentId>}): re-enqueueing the
 * same notice inserts nothing. Dispatch claiming is a conditional update per
 * row, so two dispatchers racing for the same row produce exactly one
 * winner; a row left {@link Status#SENDING} by a crashed dispatcher becomes
 * claimable again once its claim is stale.
 */
@Repository
public class NotificationOutboxRepository {

    /** QUEUED -&gt; SENDING (claimed) -&gt; SENT, back to QUEUED for retry, or FAILED (terminal). */
    public enum Status {
        QUEUED, SENDING, SENT, FAILED
    }

    /** One queued patient notice, with the template snapshot taken at enqueue time. */
    public record Entry(UUID id, UUID clinicId, UUID unavailabilityId, UUID appointmentId,
                        String idempotencyKey, String recipientPhone, String doctorName,
                        LocalDate appointmentDate, LocalTime windowStart, LocalTime windowEnd,
                        Status status, int attempts, Instant nextAttemptAt, Instant claimedAt,
                        Instant sentAt, String lastErrorCode, String lastErrorMessage,
                        Instant createdAt, Instant updatedAt) {
    }

    /** An affected appointment's notice details, read at confirmation time. */
    public record Recipient(UUID appointmentId, String recipientPhone, String doctorName,
                            LocalDate appointmentDate, LocalTime windowStart, LocalTime windowEnd,
                            boolean optedOut) {
    }

    private final JdbcClient jdbc;

    public NotificationOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The idempotency key for one appointment's notice about one unavailability. */
    public static String idempotencyKey(UUID unavailabilityId, UUID appointmentId) {
        return "unavail:" + Objects.requireNonNull(unavailabilityId, "unavailabilityId")
                + ":" + Objects.requireNonNull(appointmentId, "appointmentId");
    }

    /**
     * Patients to notify for an unavailability: appointments now
     * {@code RESCHEDULE_REQUIRED} in the affected windows (same overlap rule
     * as the preview), with the phone and template snapshot. Opted-out
     * patients are included and flagged, so the caller can record them as
     * undeliverable for manual follow-up instead of silently dropping them.
     */
    public List<Recipient> findRecipients(DoctorUnavailability record) {
        return jdbc.sql("""
                        SELECT a.id AS appointment_id, p.phone_e164, p.opted_out,
                               d.name AS doctor_name, w.slot_date, w.start_time, w.end_time
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        JOIN t_patient_master p ON p.id = a.patient_id
                        JOIN t_doctor_master d ON d.id = a.doctor_id
                        WHERE a.clinic_id = :c AND a.doctor_id = :d
                          AND a.status = 'RESCHEDULE_REQUIRED'
                          AND w.clinic_id = :c AND w.doctor_id = :d AND w.slot_date = :date
                          AND (:from IS NULL OR (w.start_time < :to AND w.end_time > :from))
                        ORDER BY w.start_time, a.queue_position NULLS LAST, a.id
                        """)
                .param("c", record.clinicId())
                .param("d", record.doctorId())
                .param("date", record.unavailableDate())
                .param("from", record.fromTime(), Types.TIME)
                .param("to", record.toTime(), Types.TIME)
                .query((rs, i) -> new Recipient(
                        rs.getObject("appointment_id", UUID.class),
                        rs.getString("phone_e164"),
                        rs.getString("doctor_name"),
                        rs.getObject("slot_date", LocalDate.class),
                        rs.getObject("start_time", LocalTime.class),
                        rs.getObject("end_time", LocalTime.class),
                        rs.getBoolean("opted_out")))
                .list();
    }

    /**
     * Enqueues one notice; returns true only when this call inserted it.
     * A repeat enqueue of the same {@code unavail:<id>:<appointmentId>} key
     * (retried confirmation) inserts nothing and returns false.
     * {@code initialStatus} is {@link Status#QUEUED} normally, or
     * {@link Status#FAILED} with an error for a notice that must never be
     * sent (patient opted out) but must stay queryable.
     */
    public boolean enqueue(UUID clinicId, UUID unavailabilityId, Recipient recipient,
                           Status initialStatus, String errorCode, String errorMessage, Instant now) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(recipient, "recipient");
        Objects.requireNonNull(initialStatus, "initialStatus");
        // INSERT ... WHERE NOT EXISTS instead of ON CONFLICT: confirmation
        // holds the unavailability row lock, so enqueues for one record are
        // serialised and the existence check cannot race; the unique key
        // constraint remains the backstop. (Also portable to the H2 tests.)
        int inserted = jdbc.sql("""
                        INSERT INTO t_notification_outbox
                            (id, clinic_id, unavailability_id, appointment_id, idempotency_key,
                             recipient_phone, doctor_name, appointment_date, window_start, window_end,
                             status, next_attempt_at, last_error_code, last_error_message)
                        SELECT :id, :c, :u, :a, :k, :phone, :doctor, :date, :start, :end,
                               :status, :now, :ec, :em
                        WHERE NOT EXISTS (
                            SELECT 1 FROM t_notification_outbox WHERE idempotency_key = :k)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .param("a", recipient.appointmentId())
                .param("k", idempotencyKey(unavailabilityId, recipient.appointmentId()))
                .param("phone", recipient.recipientPhone())
                .param("doctor", recipient.doctorName())
                .param("date", recipient.appointmentDate(), Types.DATE)
                .param("start", recipient.windowStart(), Types.TIME)
                .param("end", recipient.windowEnd(), Types.TIME)
                .param("status", initialStatus.name())
                .param("now", Timestamp.from(now))
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update();
        return inserted > 0;
    }

    /**
     * Claims up to {@code limit} due notices for dispatch, oldest first:
     * {@link Status#QUEUED} rows whose retry time has arrived, plus
     * {@link Status#SENDING} rows whose claim is older than
     * {@code staleBefore} (a dispatcher died mid-send). Each claim is a
     * conditional update that increments {@code attempts}, so concurrent
     * dispatchers can never claim the same row twice.
     */
    public List<Entry> claimDue(Instant now, Instant staleBefore, int limit) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(staleBefore, "staleBefore");
        if (limit <= 0) {
            return List.of();
        }
        List<UUID> candidates = jdbc.sql("""
                        SELECT id FROM t_notification_outbox
                        WHERE (status = 'QUEUED' AND next_attempt_at <= :now)
                           OR (status = 'SENDING' AND claimed_at <= :stale)
                        ORDER BY created_at, appointment_date, window_start, id
                        LIMIT :limit
                        """)
                .param("now", Timestamp.from(now))
                .param("stale", Timestamp.from(staleBefore))
                .param("limit", limit)
                .query(UUID.class)
                .list();
        List<Entry> claimed = new ArrayList<>();
        for (UUID id : candidates) {
            int updated = jdbc.sql("""
                            UPDATE t_notification_outbox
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
                findById(id).ifPresent(claimed::add);
            }
        }
        return claimed;
    }

    /** Records successful dispatch. Only a claimed (SENDING) row can move to SENT. */
    public boolean markSent(UUID id, Instant sentAt) {
        int updated = jdbc.sql("""
                        UPDATE t_notification_outbox
                        SET status = 'SENT', sent_at = :at, last_error_code = NULL,
                            last_error_message = NULL, updated_at = NOW()
                        WHERE id = :id AND status = 'SENDING'
                        """)
                .param("id", id)
                .param("at", Timestamp.from(Objects.requireNonNull(sentAt, "sentAt")))
                .update();
        return updated > 0;
    }

    /** Puts a claimed row back in the queue for a later retry, recording why it failed. */
    public boolean markRetry(UUID id, Instant nextAttemptAt, String errorCode, String errorMessage) {
        int updated = jdbc.sql("""
                        UPDATE t_notification_outbox
                        SET status = 'QUEUED', next_attempt_at = :next, claimed_at = NULL,
                            last_error_code = :ec, last_error_message = :em, updated_at = NOW()
                        WHERE id = :id AND status = 'SENDING'
                        """)
                .param("id", id)
                .param("next", Timestamp.from(Objects.requireNonNull(nextAttemptAt, "nextAttemptAt")))
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update();
        return updated > 0;
    }

    /** Terminal failure: no more automatic retries; stays queryable for manual follow-up. */
    public boolean markFailed(UUID id, String errorCode, String errorMessage) {
        int updated = jdbc.sql("""
                        UPDATE t_notification_outbox
                        SET status = 'FAILED', claimed_at = NULL,
                            last_error_code = :ec, last_error_message = :em, updated_at = NOW()
                        WHERE id = :id AND status = 'SENDING'
                        """)
                .param("id", id)
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update();
        return updated > 0;
    }

    public Optional<Entry> findById(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id")
                .param("id", id)
                .query(NotificationOutboxRepository::map)
                .optional();
    }

    /** Every notice queued for one unavailability, oldest first; optionally one status only. */
    public List<Entry> findByUnavailability(UUID clinicId, UUID unavailabilityId, Status status) {
        String sql = SELECT + " WHERE clinic_id = :c AND unavailability_id = :u"
                + (status == null ? "" : " AND status = :status")
                + " ORDER BY appointment_date, window_start, created_at, id";
        var query = jdbc.sql(sql).param("c", clinicId).param("u", unavailabilityId);
        if (status != null) {
            query = query.param("status", status.name());
        }
        return query.query(NotificationOutboxRepository::map).list();
    }

    /** Failed/undeliverable notices of a clinic, oldest first, for manual follow-up. */
    public List<Entry> findFailed(UUID clinicId, int limit) {
        return jdbc.sql(SELECT + """
                         WHERE clinic_id = :c AND status = 'FAILED'
                         ORDER BY created_at, id
                         LIMIT :limit
                        """)
                .param("c", clinicId)
                .param("limit", Math.max(1, limit))
                .query(NotificationOutboxRepository::map)
                .list();
    }

    public long countByUnavailability(UUID clinicId, UUID unavailabilityId) {
        Long count = jdbc.sql("""
                        SELECT COUNT(*) FROM t_notification_outbox
                        WHERE clinic_id = :c AND unavailability_id = :u
                        """)
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .query(Long.class)
                .single();
        return count == null ? 0 : count;
    }

    private static final String SELECT = """
            SELECT id, clinic_id, unavailability_id, appointment_id, idempotency_key,
                   recipient_phone, doctor_name, appointment_date, window_start, window_end,
                   status, attempts, next_attempt_at, claimed_at, sent_at,
                   last_error_code, last_error_message, created_at, updated_at
            FROM t_notification_outbox
            """;

    private static Entry map(ResultSet rs, int rowNum) throws SQLException {
        return new Entry(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("unavailability_id", UUID.class),
                rs.getObject("appointment_id", UUID.class),
                rs.getString("idempotency_key"),
                rs.getString("recipient_phone"),
                rs.getString("doctor_name"),
                rs.getObject("appointment_date", LocalDate.class),
                rs.getObject("window_start", LocalTime.class),
                rs.getObject("window_end", LocalTime.class),
                Status.valueOf(rs.getString("status")),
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
