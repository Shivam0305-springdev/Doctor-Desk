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
 * Persistence for {@code t_doctor_unavailability} (migration V5, issue #19).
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

    public enum Status {
        DRAFT, NOTIFIED, CLOSED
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
