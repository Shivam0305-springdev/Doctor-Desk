package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Persistence for {@code t_doctor_unavailability} (migration V5, issue #19)
 * and for applying an unavailability's impact on slot windows and
 * appointments (issue #20).
 * Follows the existing JdbcClient + record pattern used by the other
 * repositories; clinic tables have no JPA entities in this codebase.
 *
 * <p>A full-day record has a null time range; a partial record has both
 * {@code fromTime} and {@code toTime} with {@code fromTime < toTime}. The
 * same rule is enforced by the {@code chk_unavailability_time_range}
 * database constraint. {@code reasonInternal} is staff-only and must never
 * be sent to patients.
 */
@Repository
public class DoctorUnavailabilityRepository {

    public enum Kind {
        BREAK, LEAVE
    }

    /**
     * Lifecycle: {@code DRAFT} (previewed, nothing sent) -&gt; {@code CONFIRMED}
     * (staff explicitly confirmed, issue #14; notification enqueue/dispatch is
     * issue #16) -&gt; {@code NOTIFIED} (patients notified) -&gt; {@code CLOSED}.
     * Anything except {@code CLOSED} is open and still blocks bookings.
     */
    public enum Status {
        DRAFT, CONFIRMED, NOTIFIED, CLOSED
    }

    public record DoctorUnavailability(UUID id, UUID clinicId, UUID doctorId, LocalDate unavailableDate,
                                       LocalTime fromTime, LocalTime toTime, Kind kind, String reasonInternal,
                                       Status status, String createdBy, Instant createdAt, Instant updatedAt) {

        public DoctorUnavailability {
            Objects.requireNonNull(clinicId, "clinicId");
            Objects.requireNonNull(doctorId, "doctorId");
            Objects.requireNonNull(unavailableDate, "unavailableDate");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(status, "status");
            validateTimeRange(fromTime, toTime);
        }

        public boolean isFullDay() {
            return fromTime == null && toTime == null;
        }

        /** True when this record covers the given clinic-local time on its date. */
        public boolean covers(LocalTime time) {
            return isFullDay() || (!time.isBefore(fromTime) && time.isBefore(toTime));
        }

        /**
         * True when this record overlaps the half-open clinic-local range
         * {@code [start, end)} on its date: always for a full-day record,
         * and for a partial record whenever the ranges share more than a
         * boundary instant (a range ending exactly at {@code fromTime} or
         * starting exactly at {@code toTime} does not overlap). This is the
         * same overlap rule the window-blocking SQL applies, shared with
         * daily slot generation (issue #22) so both agree on which windows
         * an unavailability covers.
         */
        public boolean overlaps(LocalTime start, LocalTime end) {
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            if (!start.isBefore(end)) {
                throw new IllegalArgumentException("start must be before end");
            }
            return isFullDay() || (start.isBefore(toTime) && end.isAfter(fromTime));
        }
    }

    /** Validates the full-day / partial-range rule shared with the DB constraint. */
    static void validateTimeRange(LocalTime fromTime, LocalTime toTime) {
        if ((fromTime == null) != (toTime == null)) {
            throw new IllegalArgumentException(
                    "fromTime and toTime must both be null (full day) or both be set (partial range)");
        }
        if (fromTime != null && !fromTime.isBefore(toTime)) {
            throw new IllegalArgumentException("fromTime must be before toTime");
        }
    }

    private final JdbcClient jdbc;

    public DoctorUnavailabilityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a new unavailability record in {@link Status#DRAFT}. The id is
     * generated here so the insert does not depend on a RETURNING clause.
     */
    public DoctorUnavailability insert(UUID clinicId, UUID doctorId, LocalDate unavailableDate,
                                       LocalTime fromTime, LocalTime toTime, Kind kind,
                                       String reasonInternal, String createdBy) {
        DoctorUnavailability record = new DoctorUnavailability(UUID.randomUUID(), clinicId, doctorId,
                unavailableDate, fromTime, toTime, kind, reasonInternal, Status.DRAFT, createdBy, null, null);
        jdbc.sql("""
                        INSERT INTO t_doctor_unavailability
                            (id, clinic_id, doctor_id, unavailable_date, from_time, to_time,
                             kind, reason_internal, status, created_by)
                        VALUES (:id, :c, :d, :date, :from, :to, :kind, :reason, :status, :by)
                        """)
                .param("id", record.id())
                .param("c", clinicId)
                .param("d", doctorId)
                .param("date", unavailableDate)
                .param("from", fromTime, Types.TIME)
                .param("to", toTime, Types.TIME)
                .param("kind", kind.name())
                .param("reason", reasonInternal, Types.VARCHAR)
                .param("status", Status.DRAFT.name())
                .param("by", createdBy, Types.VARCHAR)
                .update();
        return findById(clinicId, record.id()).orElse(record);
    }

    public Optional<DoctorUnavailability> findById(UUID clinicId, UUID id) {
        return jdbc.sql(SELECT + " WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId)
                .param("id", id)
                .query(DoctorUnavailabilityRepository::map)
                .optional();
    }

    /** All records for a doctor on a date, oldest first. */
    public List<DoctorUnavailability> findForDoctorOnDate(UUID clinicId, UUID doctorId, LocalDate date) {
        return jdbc.sql(SELECT + """
                         WHERE clinic_id = :c AND doctor_id = :d AND unavailable_date = :date
                         ORDER BY created_at, id
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("date", date)
                .query(DoctorUnavailabilityRepository::map)
                .list();
    }

    /** Records still in effect for a doctor on a date (anything not CLOSED). */
    public List<DoctorUnavailability> findOpenForDoctorOnDate(UUID clinicId, UUID doctorId, LocalDate date) {
        return jdbc.sql(SELECT + """
                         WHERE clinic_id = :c AND doctor_id = :d AND unavailable_date = :date
                           AND status <> 'CLOSED'
                         ORDER BY created_at, id
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("date", date)
                .query(DoctorUnavailabilityRepository::map)
                .list();
    }

    /** A slot window overlapping an unavailability range. */
    public record AffectedWindow(UUID id, String windowCode, LocalTime start, LocalTime end) {
    }

    /**
     * Same as {@link #findById} but locks the row for the rest of the caller's
     * transaction, so two concurrent previews of one record cannot interleave.
     */
    public Optional<DoctorUnavailability> findByIdForUpdate(UUID clinicId, UUID id) {
        return jdbc.sql(SELECT + " WHERE clinic_id = :c AND id = :id FOR UPDATE")
                .param("c", clinicId)
                .param("id", id)
                .query(DoctorUnavailabilityRepository::map)
                .optional();
    }

    /**
     * Deactivates every window of the doctor on the unavailable date that
     * overlaps the range (all of them for a full day): {@code is_active} and
     * {@code is_available} go false and the status becomes {@code BLOCKED}, so
     * the booking seat update can no longer take them. Windows already fully
     * deactivated are left alone (no version bump), which keeps a repeat
     * preview idempotent. Returns how many windows this call deactivated.
     *
     * <p>Callers must run this inside a transaction, before inspecting
     * appointments: the update's row locks are what serialise this against a
     * concurrent booking taking a seat in the same window.
     */
    public int blockAffectedWindows(DoctorUnavailability record) {
        return jdbc.sql("""
                        UPDATE t_slot_windows
                        SET is_active = FALSE, is_available = FALSE, status = 'BLOCKED',
                            version = version + 1, updated_at = NOW()
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date = :date
                          AND (:from IS NULL OR (start_time < :to AND end_time > :from))
                          AND NOT (is_active = FALSE AND is_available = FALSE AND status = 'BLOCKED')
                        """)
                .param("c", record.clinicId())
                .param("d", record.doctorId())
                .param("date", record.unavailableDate())
                .param("from", record.fromTime(), Types.TIME)
                .param("to", record.toTime(), Types.TIME)
                .update();
    }

    /** Every window overlapping the range, whether or not it was already blocked, in start-time order. */
    public List<AffectedWindow> findAffectedWindows(DoctorUnavailability record) {
        return jdbc.sql("""
                        SELECT id, window_code, start_time, end_time
                        FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date = :date
                          AND (:from IS NULL OR (start_time < :to AND end_time > :from))
                        ORDER BY start_time, id
                        """)
                .param("c", record.clinicId())
                .param("d", record.doctorId())
                .param("date", record.unavailableDate())
                .param("from", record.fromTime(), Types.TIME)
                .param("to", record.toTime(), Types.TIME)
                .query((rs, i) -> new AffectedWindow(
                        rs.getObject("id", UUID.class),
                        rs.getString("window_code"),
                        rs.getObject("start_time", LocalTime.class),
                        rs.getObject("end_time", LocalTime.class)))
                .list();
    }

    /**
     * Moves eligible appointments ({@code BOOKED_EXPECTED} / {@code CONFIRMED})
     * in the affected windows to {@code RESCHEDULE_REQUIRED}. Completed,
     * no-show, cancelled and overflow-review appointments are skipped, and
     * nothing is cancelled. Returns how many appointments this call moved.
     * Run inside the same transaction as {@link #blockAffectedWindows}, after it.
     */
    public int markEligibleAppointmentsRescheduleRequired(DoctorUnavailability record) {
        return jdbc.sql("""
                        UPDATE t_appointment_master
                        SET status = 'RESCHEDULE_REQUIRED', updated_at = NOW()
                        WHERE clinic_id = :c AND doctor_id = :d
                          AND status IN ('BOOKED_EXPECTED', 'CONFIRMED')
                          AND slot_window_id IN (
                              SELECT id FROM t_slot_windows
                              WHERE clinic_id = :c AND doctor_id = :d AND slot_date = :date
                                AND (:from IS NULL OR (start_time < :to AND end_time > :from)))
                        """)
                .param("c", record.clinicId())
                .param("d", record.doctorId())
                .param("date", record.unavailableDate())
                .param("from", record.fromTime(), Types.TIME)
                .param("to", record.toTime(), Types.TIME)
                .update();
    }

    /**
     * Identifiers of the appointments now {@code RESCHEDULE_REQUIRED} in the
     * affected windows, in window start-time / queue order. Includes any that
     * were already in that state, so a repeat preview reports the same list
     * staff would confirm against.
     */
    public List<UUID> findRescheduleRequiredAppointmentIds(DoctorUnavailability record) {
        return jdbc.sql("""
                        SELECT a.id
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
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
                .query(UUID.class)
                .list();
    }

    /**
     * Moves a record from one status to another only if it is still in the
     * expected status; returns false when no such record exists in the clinic
     * or it has already moved on. This conditional update is what makes a
     * repeated confirmation a no-op instead of a second transition.
     */
    public boolean transitionStatus(UUID clinicId, UUID id, Status from, Status to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        int updated = jdbc.sql("""
                        UPDATE t_doctor_unavailability
                        SET status = :to, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id AND status = :from
                        """)
                .param("to", to.name())
                .param("from", from.name())
                .param("c", clinicId)
                .param("id", id)
                .update();
        return updated > 0;
    }

    /** Moves a record to a new status; returns false when no such record exists in the clinic. */
    public boolean updateStatus(UUID clinicId, UUID id, Status status) {
        Objects.requireNonNull(status, "status");
        int updated = jdbc.sql("""
                        UPDATE t_doctor_unavailability
                        SET status = :status, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id
                        """)
                .param("status", status.name())
                .param("c", clinicId)
                .param("id", id)
                .update();
        return updated > 0;
    }

    private static final String SELECT = """
            SELECT id, clinic_id, doctor_id, unavailable_date, from_time, to_time,
                   kind, reason_internal, status, created_by, created_at, updated_at
            FROM t_doctor_unavailability
            """;

    private static DoctorUnavailability map(ResultSet rs, int rowNum) throws SQLException {
        return new DoctorUnavailability(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("doctor_id", UUID.class),
                rs.getObject("unavailable_date", LocalDate.class),
                rs.getObject("from_time", LocalTime.class),
                rs.getObject("to_time", LocalTime.class),
                Kind.valueOf(rs.getString("kind")),
                rs.getString("reason_internal"),
                Status.valueOf(rs.getString("status")),
                rs.getString("created_by"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
