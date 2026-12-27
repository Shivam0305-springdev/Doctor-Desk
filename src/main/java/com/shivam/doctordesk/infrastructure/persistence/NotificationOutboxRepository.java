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

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;

/**
 * Persistence for {@code t_notification_outbox} (migration V7, issue #16;
 * notice kinds and follow-up tracking in V8, issue #18): the queue of
 * doctor-unavailability patient notices between staff confirmation and
 * WhatsApp dispatch. Follows the existing JdbcClient + record pattern;
 * clinic tables have no JPA entities in this codebase.
 *
 * <p>Each affected appointment gets at most one {@link Kind#INITIAL} notice
 * (idempotency key {@code unavail:<unavailabilityId>:<appointmentId>}) and
 * at most one {@link Kind#REMINDER} notice (key
 * {@code unavail-reminder:<unavailabilityId>:<appointmentId>}), enforced by
 * the unique keys and the {@code (unavailability, appointment, kind)}
 * constraint: re-enqueueing either inserts nothing, and a reminder can
 * never be deduplicated away against the initial notice it follows up.
 * Dispatch claiming is a conditional update per row, so two dispatchers
 * racing for the same row produce exactly one winner; a row left
 * {@link Status#SENDING} by a crashed dispatcher becomes claimable again
 * once its claim is stale.
 */
@Repository
public class NotificationOutboxRepository {

    /**
     * QUEUED -&gt; SENDING (claimed) -&gt; SENT, back to QUEUED for retry,
     * FAILED (terminal, manual follow-up), or SKIPPED (terminal: the patient
     * already decided before dispatch, so sending would be a stale notice).
     */
    public enum Status {
        QUEUED, SENDING, SENT, FAILED, SKIPPED
    }

    /** The first notice about an unavailability, and its one reminder (issue #18). */
    public enum Kind {
        INITIAL, REMINDER
    }

    /** Why a still-undecided appointment needs receptionist follow-up (issue #18). */
    public enum FollowUpReason {
        /** A notice could not be delivered (opted out, undeliverable, clinic inactive). */
        FAILED_DELIVERY,
        /** The initial notice was delivered, the reminder delay has passed, and
         *  the patient still has not rescheduled or cancelled. */
        NON_RESPONDER
    }

    /** One queued patient notice, with the template snapshot taken at enqueue time. */
    public record Entry(UUID id, UUID clinicId, UUID unavailabilityId, UUID appointmentId,
                        Kind kind, String idempotencyKey, String recipientPhone, String doctorName,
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

    /**
     * A delivered initial notice whose patient still has not decided, due its
     * one reminder (issue #18). Phone and opt-out are read current; the
     * doctor/date/window snapshot is carried over from the initial notice.
     */
    public record ReminderCandidate(UUID clinicId, UUID unavailabilityId, UUID appointmentId,
                                    String recipientPhone, String doctorName,
                                    LocalDate appointmentDate, LocalTime windowStart,
                                    LocalTime windowEnd, boolean optedOut, Instant initialSentAt) {
    }

    /**
     * One receptionist follow-up row (issue #18): an appointment still
     * {@code RESCHEDULE_REQUIRED} (pending the patient's decision, never
     * auto-cancelled) whose notice failed or whose patient has not responded
     * within the reminder delay, with the full delivery context of both the
     * initial notice and the reminder (reminder fields are null until one
     * is enqueued).
     */
    public record FollowUp(FollowUpReason reason, UUID clinicId, UUID unavailabilityId,
                           UUID appointmentId, String appointmentStatus, Integer queuePosition,
                           UUID patientId, String patientName, String recipientPhone,
                           UUID doctorId, String doctorName, LocalDate appointmentDate,
                           LocalTime windowStart, LocalTime windowEnd,
                           Status initialStatus, int initialAttempts, Instant initialSentAt,
                           String initialErrorCode, String initialErrorMessage,
                           Status reminderStatus, Integer reminderAttempts, Instant reminderSentAt,
                           String reminderErrorCode, String reminderErrorMessage) {
    }

    private final JdbcClient jdbc;

    public NotificationOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The idempotency key for one appointment's initial notice about one unavailability. */
    public static String idempotencyKey(UUID unavailabilityId, UUID appointmentId) {
        return "unavail:" + Objects.requireNonNull(unavailabilityId, "unavailabilityId")
                + ":" + Objects.requireNonNull(appointmentId, "appointmentId");
    }

    /**
     * The idempotency key for the one reminder. Deliberately distinct from
     * the initial key, so the idempotent outbound path sends the reminder
     * instead of treating it as a duplicate of the first notice, while a
     * retried reminder enqueue/dispatch still cannot send it twice.
     */
    public static String reminderIdempotencyKey(UUID unavailabilityId, UUID appointmentId) {
        return "unavail-reminder:" + Objects.requireNonNull(unavailabilityId, "unavailabilityId")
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
     * Enqueues one initial notice; returns true only when this call inserted
     * it. A repeat enqueue of the same {@code unavail:<id>:<appointmentId>}
     * key (retried confirmation) inserts nothing and returns false.
     * {@code initialStatus} is {@link Status#QUEUED} normally, or
     * {@link Status#FAILED} with an error for a notice that must never be
     * sent (patient opted out) but must stay queryable.
     */
    public boolean enqueue(UUID clinicId, UUID unavailabilityId, Recipient recipient,
                           Status initialStatus, String errorCode, String errorMessage, Instant now) {
        Objects.requireNonNull(recipient, "recipient");
        return insert(clinicId, unavailabilityId, recipient.appointmentId(), Kind.INITIAL,
                idempotencyKey(unavailabilityId, recipient.appointmentId()),
                recipient.recipientPhone(), recipient.doctorName(), recipient.appointmentDate(),
                recipient.windowStart(), recipient.windowEnd(),
                initialStatus, errorCode, errorMessage, now);
    }

    /**
     * Enqueues the one reminder for a candidate; returns true only when this
     * call inserted it. Retried reminder scheduling (or two schedulers
     * racing) inserts nothing twice: the reminder idempotency key and the
     * {@code (unavailability, appointment, REMINDER)} constraint are the
     * backstop, and a lost race is reported as "not inserted", not an error.
     */
    public boolean enqueueReminder(ReminderCandidate candidate, Status initialStatus,
                                   String errorCode, String errorMessage, Instant now) {
        Objects.requireNonNull(candidate, "candidate");
        try {
            return insert(candidate.clinicId(), candidate.unavailabilityId(), candidate.appointmentId(),
                    Kind.REMINDER,
                    reminderIdempotencyKey(candidate.unavailabilityId(), candidate.appointmentId()),
                    candidate.recipientPhone(), candidate.doctorName(), candidate.appointmentDate(),
                    candidate.windowStart(), candidate.windowEnd(),
                    initialStatus, errorCode, errorMessage, now);
        } catch (DataIntegrityViolationException e) {
            // Another scheduler inserted the reminder between the candidate
            // scan and this insert; exactly one reminder exists either way.
            return false;
        }
    }

    private boolean insert(UUID clinicId, UUID unavailabilityId, UUID appointmentId, Kind kind,
                           String key, String recipientPhone, String doctorName,
                           LocalDate appointmentDate, LocalTime windowStart, LocalTime windowEnd,
                           Status initialStatus, String errorCode, String errorMessage, Instant now) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(initialStatus, "initialStatus");
        // INSERT ... WHERE NOT EXISTS instead of ON CONFLICT: confirmation
        // holds the unavailability row lock, so initial enqueues for one
        // record are serialised and the existence check cannot race; the
        // unique key constraint remains the backstop (enqueueReminder
        // absorbs that race). (Also portable to the H2 tests.)
        int inserted = jdbc.sql("""
                        INSERT INTO t_notification_outbox
                            (id, clinic_id, unavailability_id, appointment_id, notice_kind,
                             idempotency_key, recipient_phone, doctor_name, appointment_date,
                             window_start, window_end, status, next_attempt_at,
                             last_error_code, last_error_message)
                        SELECT :id, :c, :u, :a, :kind, :k, :phone, :doctor, :date, :start, :end,
                               :status, :now, :ec, :em
                        WHERE NOT EXISTS (
                            SELECT 1 FROM t_notification_outbox WHERE idempotency_key = :k)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .param("a", appointmentId)
                .param("kind", kind.name())
                .param("k", key)
                .param("phone", recipientPhone)
                .param("doctor", doctorName)
                .param("date", appointmentDate, Types.DATE)
                .param("start", windowStart, Types.TIME)
                .param("end", windowEnd, Types.TIME)
                .param("status", initialStatus.name())
                .param("now", Timestamp.from(now))
                .param("ec", cut(errorCode, 50), Types.VARCHAR)
                .param("em", cut(errorMessage, 1000), Types.VARCHAR)
                .update();
        return inserted > 0;
    }

    /**
     * Initial notices due their one reminder (issue #18): delivered
     * ({@link Status#SENT}) at or before {@code sentBefore} — i.e. the
     * configured reminder delay has passed — for appointments still
     * {@code RESCHEDULE_REQUIRED} (the patient has neither rescheduled nor
     * cancelled; a decided appointment is never reminded), with no reminder
     * row yet. Oldest first, bounded by {@code limit}. A failed initial
     * notice is not reminded: it is already on the follow-up list for a
     * manual call, and re-sending to an undeliverable/opted-out number
     * would not help.
     */
    public List<ReminderCandidate> findReminderCandidates(Instant sentBefore, int limit) {
        Objects.requireNonNull(sentBefore, "sentBefore");
        if (limit <= 0) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT i.clinic_id, i.unavailability_id, i.appointment_id,
                               p.phone_e164, p.opted_out, i.doctor_name,
                               i.appointment_date, i.window_start, i.window_end, i.sent_at
                        FROM t_notification_outbox i
                        JOIN t_appointment_master a
                          ON a.id = i.appointment_id AND a.clinic_id = i.clinic_id
                        JOIN t_patient_master p ON p.id = a.patient_id
                        WHERE i.notice_kind = 'INITIAL' AND i.status = 'SENT'
                          AND i.sent_at <= :before
                          AND a.status = 'RESCHEDULE_REQUIRED'
                          AND NOT EXISTS (
                              SELECT 1 FROM t_notification_outbox r
                              WHERE r.unavailability_id = i.unavailability_id
                                AND r.appointment_id = i.appointment_id
                                AND r.notice_kind = 'REMINDER')
                        ORDER BY i.sent_at, i.appointment_date, i.window_start, i.id
                        LIMIT :limit
                        """)
                .param("before", Timestamp.from(sentBefore))
                .param("limit", limit)
                .query((rs, i) -> new ReminderCandidate(
                        rs.getObject("clinic_id", UUID.class),
                        rs.getObject("unavailability_id", UUID.class),
                        rs.getObject("appointment_id", UUID.class),
                        rs.getString("phone_e164"),
                        rs.getString("doctor_name"),
                        rs.getObject("appointment_date", LocalDate.class),
                        rs.getObject("window_start", LocalTime.class),
                        rs.getObject("window_end", LocalTime.class),
                        rs.getBoolean("opted_out"),
                        instant(rs.getTimestamp("sent_at"))))
                .list();
    }

    /**
     * The receptionist follow-up list for one clinic (issue #18): every
     * appointment still {@code RESCHEDULE_REQUIRED} — pending the patient's
     * decision, never auto-cancelled — that either could not be reached
     * ({@link FollowUpReason#FAILED_DELIVERY}: the initial notice or the
     * reminder terminally failed, including opted-out patients) or has not
     * responded within the reminder delay ({@link FollowUpReason#NON_RESPONDER}:
     * initial notice delivered at or before {@code nonResponderSentBefore}).
     * A patient who has since rescheduled or cancelled drops off the list
     * because the appointment leaves {@code RESCHEDULE_REQUIRED}; a patient
     * still inside the reminder delay is not listed yet. Appointment and
     * delivery context for both notices rides on each row so staff can call
     * without a second lookup. Soonest appointment first.
     */
    public List<FollowUp> findFollowUps(UUID clinicId, Instant nonResponderSentBefore,
                                        FollowUpReason reason, int limit) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(nonResponderSentBefore, "nonResponderSentBefore");
        // Fixed internal fragments only; the reason never reaches SQL as data.
        String reasonCondition = "";
        if (reason == FollowUpReason.FAILED_DELIVERY) {
            reasonCondition = " AND (i.status = 'FAILED' OR r.status = 'FAILED')";
        } else if (reason == FollowUpReason.NON_RESPONDER) {
            reasonCondition = " AND i.status = 'SENT' AND i.sent_at <= :before"
                    + " AND COALESCE(r.status, '') <> 'FAILED'";
        }
        return jdbc.sql("""
                        SELECT CASE WHEN i.status = 'FAILED' OR r.status = 'FAILED'
                                    THEN 'FAILED_DELIVERY' ELSE 'NON_RESPONDER' END AS reason,
                               i.clinic_id, i.unavailability_id, i.appointment_id,
                               a.status AS appointment_status, a.queue_position,
                               a.patient_id, p.full_name AS patient_name,
                               p.phone_e164 AS recipient_phone,
                               a.doctor_id, i.doctor_name, i.appointment_date,
                               i.window_start, i.window_end,
                               i.status AS initial_status, i.attempts AS initial_attempts,
                               i.sent_at AS initial_sent_at,
                               i.last_error_code AS initial_error_code,
                               i.last_error_message AS initial_error_message,
                               r.status AS reminder_status, r.attempts AS reminder_attempts,
                               r.sent_at AS reminder_sent_at,
                               r.last_error_code AS reminder_error_code,
                               r.last_error_message AS reminder_error_message
                        FROM t_notification_outbox i
                        JOIN t_appointment_master a
                          ON a.id = i.appointment_id AND a.clinic_id = i.clinic_id
                        JOIN t_patient_master p ON p.id = a.patient_id
                        LEFT JOIN t_notification_outbox r
                          ON r.unavailability_id = i.unavailability_id
                         AND r.appointment_id = i.appointment_id
                         AND r.notice_kind = 'REMINDER'
                        WHERE i.clinic_id = :c AND i.notice_kind = 'INITIAL'
                          AND a.status = 'RESCHEDULE_REQUIRED'
                          AND (i.status = 'FAILED' OR r.status = 'FAILED'
                               OR (i.status = 'SENT' AND i.sent_at <= :before))
                        """ + reasonCondition + """
                        ORDER BY i.appointment_date, i.window_start, a.queue_position NULLS LAST,
                                 i.created_at, i.appointment_id
                        LIMIT :limit
                        """)
                .param("c", clinicId)
                .param("before", Timestamp.from(nonResponderSentBefore))
                .param("limit", Math.max(1, limit))
                .query(NotificationOutboxRepository::mapFollowUp)
                .list();
    }

    /**
     * True while the appointment still awaits the patient's decision
     * ({@code RESCHEDULE_REQUIRED}) in the notice's clinic. Dispatch checks
     * this so a notice queued before the patient rescheduled/cancelled is
     * skipped instead of arriving as a stale duplicate.
     */
    public boolean isAwaitingPatientDecision(Entry entry) {
        Objects.requireNonNull(entry, "entry");
        Long count = jdbc.sql("""
                        SELECT COUNT(*) FROM t_appointment_master
                        WHERE id = :a AND clinic_id = :c AND status = 'RESCHEDULE_REQUIRED'
                        """)
                .param("a", entry.appointmentId())
                .param("c", entry.clinicId())
                .query(Long.class)
                .single();
        return count != null && count > 0;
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

    /**
     * Terminal skip: the patient already decided before dispatch, so the
     * notice must not be sent. Not a failure — it stays out of the
     * follow-up list — but the outcome is recorded, not silently dropped.
     */
    public boolean markSkipped(UUID id, String errorCode, String errorMessage) {
        int updated = jdbc.sql("""
                        UPDATE t_notification_outbox
                        SET status = 'SKIPPED', claimed_at = NULL,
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

    /** Every notice (initial and reminder) for one unavailability, optionally one status only. */
    public List<Entry> findByUnavailability(UUID clinicId, UUID unavailabilityId, Status status) {
        String sql = SELECT + " WHERE clinic_id = :c AND unavailability_id = :u"
                + (status == null ? "" : " AND status = :status")
                + " ORDER BY appointment_date, window_start, appointment_id, notice_kind, created_at, id";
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

    /** Initial notices queued for one unavailability (reminders are not confirmation output). */
    public long countByUnavailability(UUID clinicId, UUID unavailabilityId) {
        Long count = jdbc.sql("""
                        SELECT COUNT(*) FROM t_notification_outbox
                        WHERE clinic_id = :c AND unavailability_id = :u AND notice_kind = 'INITIAL'
                        """)
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .query(Long.class)
                .single();
        return count == null ? 0 : count;
    }

    private static final String SELECT = """
            SELECT id, clinic_id, unavailability_id, appointment_id, notice_kind, idempotency_key,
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
                Kind.valueOf(rs.getString("notice_kind")),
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

    private static FollowUp mapFollowUp(ResultSet rs, int rowNum) throws SQLException {
        String reminderStatus = rs.getString("reminder_status");
        int reminderAttempts = rs.getInt("reminder_attempts");
        boolean reminderAttemptsNull = rs.wasNull();
        int queuePosition = rs.getInt("queue_position");
        boolean queuePositionNull = rs.wasNull();
        return new FollowUp(
                FollowUpReason.valueOf(rs.getString("reason")),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("unavailability_id", UUID.class),
                rs.getObject("appointment_id", UUID.class),
                rs.getString("appointment_status"),
                queuePositionNull ? null : queuePosition,
                rs.getObject("patient_id", UUID.class),
                rs.getString("patient_name"),
                rs.getString("recipient_phone"),
                rs.getObject("doctor_id", UUID.class),
                rs.getString("doctor_name"),
                rs.getObject("appointment_date", LocalDate.class),
                rs.getObject("window_start", LocalTime.class),
                rs.getObject("window_end", LocalTime.class),
                Status.valueOf(rs.getString("initial_status")),
                rs.getInt("initial_attempts"),
                instant(rs.getTimestamp("initial_sent_at")),
                rs.getString("initial_error_code"),
                rs.getString("initial_error_message"),
                reminderStatus == null ? null : Status.valueOf(reminderStatus),
                reminderAttemptsNull ? null : reminderAttempts,
                instant(rs.getTimestamp("reminder_sent_at")),
                rs.getString("reminder_error_code"),
                rs.getString("reminder_error_message"));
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
