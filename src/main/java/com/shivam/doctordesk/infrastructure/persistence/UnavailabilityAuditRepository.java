package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Audit trail for doctor-unavailability actions (issue #24, parent #13,
 * migration V9). Events are written in the same transaction as the action
 * they record, so the trail can never claim something that rolled back.
 *
 * <p>Rows carry ids, actor and counts only — never the internal reason,
 * patient names or phone numbers — matching the existing log-masking and
 * data-retention practice. Notification outcomes are not duplicated here;
 * the summary reads them from {@code t_notification_outbox}, the single
 * source of truth for delivery state.
 */
@Repository
public class UnavailabilityAuditRepository {

    public enum EventType {
        CREATED, PREVIEWED, CONFIRMED, NOTIFICATIONS_ENQUEUED,
        PATIENT_RESCHEDULED, PATIENT_CANCELLED,
        /** Staff revoked a future unavailability from the portal (issue #36, V17). */
        REVOKED
    }

    public record AuditEvent(UUID id, UUID clinicId, UUID unavailabilityId, EventType eventType,
                             String actor, UUID appointmentId, Integer affectedCount,
                             Instant createdAt) {
    }

    /** Who/when plus notification and patient-response totals for one record. */
    public record AuditSummary(String createdBy, Instant createdAt,
                               String confirmedBy, Instant confirmedAt,
                               long noticesQueued, long noticesSent, long noticesFailed,
                               long noticesSkipped, long remindersQueued,
                               long patientsRescheduled, long patientsCancelled,
                               long patientsAwaitingResponse) {
    }

    private final JdbcClient jdbc;

    public UnavailabilityAuditRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(UUID clinicId, UUID unavailabilityId, EventType eventType,
                       String actor, UUID appointmentId, Integer affectedCount) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(unavailabilityId, "unavailabilityId");
        Objects.requireNonNull(eventType, "eventType");
        jdbc.sql("""
                        INSERT INTO t_unavailability_audit_event
                            (id, clinic_id, unavailability_id, event_type, actor,
                             appointment_id, affected_count)
                        VALUES (:id, :c, :u, :type, :actor, :appt, :count)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .param("type", eventType.name())
                .param("actor", actor, Types.VARCHAR)
                .param("appt", appointmentId, Types.OTHER)
                .param("count", affectedCount, Types.INTEGER)
                .update();
    }

    /**
     * Records a patient response against every unavailability that notified
     * this appointment (via the outbox link). A plain booking cancellation
     * with no unavailability notice records nothing. Returns rows written.
     */
    public int recordPatientResponse(UUID clinicId, UUID appointmentId, EventType eventType) {
        if (eventType != EventType.PATIENT_RESCHEDULED && eventType != EventType.PATIENT_CANCELLED) {
            throw new IllegalArgumentException("not a patient response event: " + eventType);
        }
        List<UUID> unavailabilityIds = jdbc.sql("""
                        SELECT DISTINCT unavailability_id FROM t_notification_outbox
                        WHERE clinic_id = :c AND appointment_id = :appt
                        """)
                .param("c", clinicId)
                .param("appt", appointmentId)
                .query(UUID.class)
                .list();
        for (UUID unavailabilityId : unavailabilityIds) {
            record(clinicId, unavailabilityId, eventType, "patient", appointmentId, null);
        }
        return unavailabilityIds.size();
    }

    /** Full trail for one record, oldest first. */
    public List<AuditEvent> findByUnavailability(UUID clinicId, UUID unavailabilityId) {
        return jdbc.sql("""
                        SELECT id, clinic_id, unavailability_id, event_type, actor,
                               appointment_id, affected_count, created_at
                        FROM t_unavailability_audit_event
                        WHERE clinic_id = :c AND unavailability_id = :u
                        ORDER BY seq
                        """)
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .query((rs, i) -> new AuditEvent(
                        rs.getObject("id", UUID.class),
                        rs.getObject("clinic_id", UUID.class),
                        rs.getObject("unavailability_id", UUID.class),
                        EventType.valueOf(rs.getString("event_type")),
                        rs.getString("actor"),
                        rs.getObject("appointment_id", UUID.class),
                        (Integer) rs.getObject("affected_count"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    /** Summary totals; empty when the record is not in this clinic. */
    public Optional<AuditSummary> summary(UUID clinicId, UUID unavailabilityId) {
        return jdbc.sql("""
                        SELECT u.created_by, u.created_at, u.confirmed_by, u.confirmed_at,
                            (SELECT COUNT(*) FROM t_notification_outbox o
                              WHERE o.unavailability_id = u.id AND o.notice_kind = 'INITIAL') AS queued,
                            (SELECT COUNT(*) FROM t_notification_outbox o
                              WHERE o.unavailability_id = u.id AND o.status = 'SENT') AS sent,
                            (SELECT COUNT(*) FROM t_notification_outbox o
                              WHERE o.unavailability_id = u.id AND o.status = 'FAILED') AS failed,
                            (SELECT COUNT(*) FROM t_notification_outbox o
                              WHERE o.unavailability_id = u.id AND o.status = 'SKIPPED') AS skipped,
                            (SELECT COUNT(*) FROM t_notification_outbox o
                              WHERE o.unavailability_id = u.id AND o.notice_kind = 'REMINDER') AS reminders,
                            (SELECT COUNT(DISTINCT appointment_id) FROM t_unavailability_audit_event e
                              WHERE e.unavailability_id = u.id
                                AND e.event_type = 'PATIENT_RESCHEDULED') AS rescheduled,
                            (SELECT COUNT(DISTINCT appointment_id) FROM t_unavailability_audit_event e
                              WHERE e.unavailability_id = u.id
                                AND e.event_type = 'PATIENT_CANCELLED') AS cancelled,
                            (SELECT COUNT(*) FROM t_appointment_master a
                              WHERE a.clinic_id = u.clinic_id AND a.doctor_id = u.doctor_id
                                AND a.status = 'RESCHEDULE_REQUIRED'
                                AND a.slot_window_id IN (
                                    SELECT w.id FROM t_slot_windows w
                                    WHERE w.clinic_id = u.clinic_id AND w.doctor_id = u.doctor_id
                                      AND w.slot_date = u.unavailable_date)) AS awaiting
                        FROM t_doctor_unavailability u
                        WHERE u.clinic_id = :c AND u.id = :u
                        """)
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .query((rs, i) -> new AuditSummary(
                        rs.getString("created_by"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("confirmed_by"),
                        rs.getTimestamp("confirmed_at") == null
                                ? null : rs.getTimestamp("confirmed_at").toInstant(),
                        rs.getLong("queued"), rs.getLong("sent"), rs.getLong("failed"),
                        rs.getLong("skipped"), rs.getLong("reminders"),
                        rs.getLong("rescheduled"), rs.getLong("cancelled"),
                        rs.getLong("awaiting")))
                .optional();
    }

    /** Stamps who confirmed and when; first confirmation wins (idempotent). */
    public void markConfirmed(UUID clinicId, UUID unavailabilityId, String actor) {
        jdbc.sql("""
                        UPDATE t_doctor_unavailability
                        SET confirmed_by = :actor, confirmed_at = NOW()
                        WHERE clinic_id = :c AND id = :u AND confirmed_at IS NULL
                        """)
                .param("actor", actor, Types.VARCHAR)
                .param("c", clinicId)
                .param("u", unavailabilityId)
                .update();
    }
}
