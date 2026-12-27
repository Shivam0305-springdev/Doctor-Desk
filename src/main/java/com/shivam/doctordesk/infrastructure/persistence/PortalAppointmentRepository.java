package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.booking.SlotWindowStatus;

/**
 * Read/write side of the clinic-portal appointment APIs (issue #34).
 * Every query is clinic-scoped: the clinic id always comes from the
 * caller's JWT ({@link ClinicPrincipal}), never from a request body, so
 * another clinic's appointment/window/patient ids simply match nothing
 * and answer 404.
 *
 * <p>Seat accounting deliberately stays in {@link BookingRepository}
 * ({@code takeSeat} / {@code releaseSeat} / {@code insertAppointment}):
 * walk-ins and portal reschedules compete for the same atomic capacity
 * as WhatsApp bookings. This repository adds the portal read models
 * (list/search, detail, day view), the row lock + guarded status update
 * behind staff transitions, staff patient create-or-match, and the
 * staff-action audit trail (migration V15).
 *
 * <p>SQL is written to run unchanged on PostgreSQL and on the H2
 * (PostgreSQL mode) test database, like the rest of the persistence
 * layer: no {@code RETURNING}, no {@code ON CONFLICT}.
 */
@Repository
public class PortalAppointmentRepository {

    /** One appointment with its patient, doctor and window, for portal reads. */
    public record AppointmentRow(UUID id, UUID clinicId, AppointmentStatus status,
                                 AppointmentSource source, Integer queuePosition,
                                 String expectedTimeNote, String notes,
                                 UUID patientId, String patientName, String patientPhone,
                                 boolean patientOptedOut,
                                 UUID doctorId, String doctorName, String specialization,
                                 UUID windowId, String windowCode, LocalDate date,
                                 LocalTime startTime, LocalTime endTime,
                                 int capacity, int bookedCount,
                                 Instant createdAt, Instant updatedAt) {

        public int seatsLeft() {
            return Math.max(0, capacity - bookedCount);
        }
    }

    /** A slot window as the portal sees it, bookable or not. */
    public record WindowRow(UUID id, UUID clinicId, UUID doctorId, String doctorName,
                            String specialization, LocalDate date, String windowCode,
                            LocalTime startTime, LocalTime endTime, int capacity,
                            int bookedCount, boolean active, boolean available,
                            SlotWindowStatus status) {

        public int seatsLeft() {
            return Math.max(0, capacity - bookedCount);
        }

        /** True when the window may take new bookings (capacity checked atomically later). */
        public boolean acceptsBookings() {
            return active && available && status != null && status.isAvailable();
        }
    }

    /** The locked appointment row behind a staff transition/reschedule. */
    public record LockedAppointment(UUID id, UUID doctorId, UUID patientId, UUID windowId,
                                    AppointmentStatus status, AppointmentSource source,
                                    String notes) {
    }

    /** A patient matched or created by phone for a walk-in. */
    public record PatientRow(UUID id, String fullName, String nameSource, boolean optedOut) {
    }

    public enum AuditEventType {
        CREATED, STATUS_CHANGED, RESCHEDULED
    }

    /** One staff action on an appointment: who, what, when (ids/status only). */
    public record AuditEvent(UUID id, UUID appointmentId, UUID actorUserId, String actorName,
                             String actorRole, AuditEventType eventType,
                             AppointmentStatus fromStatus, AppointmentStatus toStatus,
                             String detail, Instant createdAt) {
    }

    /** List filters; {@code doctorId}/{@code status}/{@code search} are optional. */
    public record ListFilter(LocalDate date, UUID doctorId, AppointmentStatus status,
                             String search, int page, int size) {
    }

    private static final String ROW_SELECT = """
            SELECT a.id, a.clinic_id, a.status, a.source, a.queue_position,
                   a.expected_time_note, a.notes,
                   p.id AS patient_id, p.full_name AS patient_name,
                   p.phone_e164 AS patient_phone, p.opted_out AS patient_opted_out,
                   d.id AS doctor_id, d.name AS doctor_name, d.specialization,
                   w.id AS window_id, w.window_code, w.slot_date,
                   w.start_time, w.end_time, w.capacity, w.booked_count,
                   a.created_at, a.updated_at
            FROM t_appointment_master a
            JOIN t_patient_master p ON p.id = a.patient_id
            JOIN t_doctor_master d ON d.id = a.doctor_id
            JOIN t_slot_windows w ON w.id = a.slot_window_id
            """;

    private final JdbcClient jdbc;

    public PortalAppointmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- reads ----------

    /**
     * One page of the clinic's appointments on {@code date}, ordered by
     * window start, doctor, then queue position — the order reception
     * works the day in. {@code search} matches patient name
     * (case-insensitive substring) or phone digits.
     */
    public List<AppointmentRow> list(UUID clinicId, ListFilter filter) {
        StringBuilder sql = new StringBuilder(ROW_SELECT)
                .append(" WHERE a.clinic_id = :c AND w.slot_date = :date ");
        List<Object[]> params = filterParams(clinicId, filter, sql);
        sql.append(" ORDER BY w.start_time, d.name, a.queue_position, a.created_at ")
                .append(" LIMIT :limit OFFSET :offset ");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString());
        for (Object[] param : params) {
            spec = spec.param((String) param[0], param[1]);
        }
        return spec.param("limit", filter.size())
                .param("offset", filter.page() * filter.size())
                .query(PortalAppointmentRepository::mapRow)
                .list();
    }

    /** Total rows matching the same filters, for pagination metadata. */
    public long count(UUID clinicId, ListFilter filter) {
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*)
                FROM t_appointment_master a
                JOIN t_patient_master p ON p.id = a.patient_id
                JOIN t_slot_windows w ON w.id = a.slot_window_id
                WHERE a.clinic_id = :c AND w.slot_date = :date
                """);
        List<Object[]> params = filterParams(clinicId, filter, sql);
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString());
        for (Object[] param : params) {
            spec = spec.param((String) param[0], param[1]);
        }
        Long total = spec.query(Long.class).single();
        return total == null ? 0 : total;
    }

    private List<Object[]> filterParams(UUID clinicId, ListFilter filter, StringBuilder sql) {
        List<Object[]> params = new ArrayList<>();
        params.add(new Object[]{"c", clinicId});
        params.add(new Object[]{"date", filter.date()});
        if (filter.doctorId() != null) {
            sql.append(" AND a.doctor_id = :doctor ");
            params.add(new Object[]{"doctor", filter.doctorId()});
        }
        if (filter.status() != null) {
            sql.append(" AND a.status = :status ");
            params.add(new Object[]{"status", filter.status().name()});
        }
        String search = filter.search() == null ? "" : filter.search().strip();
        if (!search.isEmpty()) {
            // Name substring (LIKE wildcards in the term are escaped so a
            // search for "%" cannot match everyone) or phone digits.
            String digits = search.replaceAll("\\D", "");
            sql.append("""
                     AND (LOWER(p.full_name) LIKE :namePattern ESCAPE '\\'
                          OR (:digits <> '' AND p.phone_e164 LIKE :phonePattern))
                    """);
            params.add(new Object[]{"namePattern",
                    "%" + escapeLike(search.toLowerCase(java.util.Locale.ROOT)) + "%"});
            params.add(new Object[]{"digits", digits});
            params.add(new Object[]{"phonePattern", "%" + digits + "%"});
        }
        return params;
    }

    private static String escapeLike(String term) {
        return term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** One appointment of this clinic; empty for another clinic's id. */
    public Optional<AppointmentRow> findById(UUID clinicId, UUID appointmentId) {
        return jdbc.sql(ROW_SELECT + " WHERE a.clinic_id = :c AND a.id = :a ")
                .param("c", clinicId)
                .param("a", appointmentId)
                .query(PortalAppointmentRepository::mapRow)
                .optional();
    }

    /**
     * Every active window of the clinic on {@code date} (optionally one
     * doctor), including blocked/unavailable ones so reception sees the
     * whole day, ordered for the day-view aggregation.
     */
    public List<WindowRow> windowsForDay(UUID clinicId, LocalDate date, UUID doctorId) {
        String sql = """
                SELECT w.id, w.clinic_id, w.doctor_id, d.name AS doctor_name,
                       d.specialization, w.slot_date, w.window_code,
                       w.start_time, w.end_time, w.capacity, w.booked_count,
                       w.is_active, w.is_available, w.status
                FROM t_slot_windows w
                JOIN t_doctor_master d ON d.id = w.doctor_id
                WHERE w.clinic_id = :c AND w.slot_date = :date AND w.is_active = TRUE
                """ + (doctorId == null ? "" : " AND w.doctor_id = :doctor ")
                + " ORDER BY d.name, w.start_time, w.window_code ";
        JdbcClient.StatementSpec spec = jdbc.sql(sql)
                .param("c", clinicId)
                .param("date", date);
        if (doctorId != null) {
            spec = spec.param("doctor", doctorId);
        }
        return spec.query(PortalAppointmentRepository::mapWindow).list();
    }

    /**
     * The live queue of one window: appointments still holding a place
     * (expected, arrived, awaiting reschedule, overflow review) in queue
     * order. Terminal appointments are history, not queue.
     */
    public List<AppointmentRow> queueForWindow(UUID clinicId, UUID windowId) {
        return jdbc.sql(ROW_SELECT + """
                         WHERE a.clinic_id = :c AND a.slot_window_id = :w
                           AND a.status IN ('BOOKED_EXPECTED', 'CONFIRMED',
                                            'RESCHEDULE_REQUIRED', 'OVERFLOW_REVIEW')
                         ORDER BY a.queue_position, a.created_at
                        """)
                .param("c", clinicId)
                .param("w", windowId)
                .query(PortalAppointmentRepository::mapRow)
                .list();
    }

    /** One window of this clinic whatever its state; empty for another clinic's id. */
    public Optional<WindowRow> findWindow(UUID clinicId, UUID windowId) {
        return jdbc.sql("""
                        SELECT w.id, w.clinic_id, w.doctor_id, d.name AS doctor_name,
                               d.specialization, w.slot_date, w.window_code,
                               w.start_time, w.end_time, w.capacity, w.booked_count,
                               w.is_active, w.is_available, w.status
                        FROM t_slot_windows w
                        JOIN t_doctor_master d ON d.id = w.doctor_id
                        WHERE w.clinic_id = :c AND w.id = :w
                        """)
                .param("c", clinicId)
                .param("w", windowId)
                .query(PortalAppointmentRepository::mapWindow)
                .optional();
    }

    // ---------- staff transitions ----------

    /**
     * Lock the appointment row for the caller's transaction. Concurrent
     * staff actions on the same appointment serialize on this lock, so
     * the status the caller validates is the status it then updates —
     * the exactly-once mechanism behind double-cancel safety, mirroring
     * {@link BookingRepository#cancel}.
     */
    public Optional<LockedAppointment> lockAppointment(UUID clinicId, UUID appointmentId) {
        return jdbc.sql("""
                        SELECT id, doctor_id, patient_id, slot_window_id, status, source, notes
                        FROM t_appointment_master
                        WHERE clinic_id = :c AND id = :a
                        FOR UPDATE
                        """)
                .param("c", clinicId)
                .param("a", appointmentId)
                .query((rs, i) -> new LockedAppointment(
                        rs.getObject("id", UUID.class),
                        rs.getObject("doctor_id", UUID.class),
                        rs.getObject("patient_id", UUID.class),
                        rs.getObject("slot_window_id", UUID.class),
                        AppointmentStatus.fromDb(rs.getString("status")),
                        AppointmentSource.fromDb(rs.getString("source")),
                        rs.getString("notes")))
                .optional();
    }

    /**
     * Guarded status update: only moves the appointment when it is still
     * in {@code fromStatus}. Returns false when a concurrent action got
     * there first; the caller must then change nothing else (in
     * particular, not return the seat a second time).
     */
    public boolean updateStatus(UUID clinicId, UUID appointmentId,
                                AppointmentStatus fromStatus, AppointmentStatus toStatus) {
        int updated = jdbc.sql("""
                        UPDATE t_appointment_master
                        SET status = :to, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :a AND status = :from
                        """)
                .param("to", toStatus.name())
                .param("c", clinicId)
                .param("a", appointmentId)
                .param("from", fromStatus.name())
                .update();
        return updated > 0;
    }

    /** Staff note captured at walk-in creation. */
    public void updateNotes(UUID clinicId, UUID appointmentId, String notes) {
        jdbc.sql("""
                        UPDATE t_appointment_master SET notes = :n, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :a
                        """)
                .param("n", notes, Types.VARCHAR)
                .param("c", clinicId)
                .param("a", appointmentId)
                .update();
    }

    // ---------- patients ----------

    /**
     * Create-or-match a patient by phone within the clinic for a
     * walk-in/portal booking. The insert-if-absent single statement
     * (same pattern as {@link SlotWindowRepository#insertIfAbsent})
     * keeps the SQL identical on PostgreSQL and H2; the
     * {@code (clinic_id, phone_e164)} unique constraint remains the
     * final guard, so two receptions racing the same new phone cannot
     * create two patients — the loser's transaction fails and a retry
     * matches the winner's row.
     *
     * <p>A staff-typed name is recorded with {@code STAFF_ENTERED}
     * provenance (issue #31) when the patient is new, has no name yet,
     * or only has a WhatsApp profile name. A name the patient confirmed
     * themselves is never overwritten by a desk typo.
     */
    public PatientRow resolveStaffPatient(UUID clinicId, String phoneE164, String fullName) {
        String name = fullName == null || fullName.isBlank() ? null : fullName.strip();
        jdbc.sql("""
                        INSERT INTO t_patient_master
                            (id, clinic_id, phone_e164, full_name, name_source)
                        SELECT CAST(:id AS UUID), CAST(:c AS UUID), CAST(:p AS VARCHAR),
                               CAST(:n AS VARCHAR),
                               CASE WHEN CAST(:n AS VARCHAR) IS NULL THEN NULL
                                    ELSE 'STAFF_ENTERED' END
                        WHERE NOT EXISTS (
                            SELECT 1 FROM t_patient_master
                            WHERE clinic_id = :c AND phone_e164 = :p)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", clinicId)
                .param("p", phoneE164)
                .param("n", name, Types.VARCHAR)
                .update();
        PatientRow patient = findPatientByPhone(clinicId, phoneE164)
                .orElseThrow(() -> new IllegalStateException(
                        "patient create-or-match produced no row"));
        if (name != null && !name.equals(patient.fullName())
                && !"PATIENT_CONFIRMED".equals(patient.nameSource())) {
            jdbc.sql("""
                            UPDATE t_patient_master
                            SET full_name = :n, name_source = 'STAFF_ENTERED', updated_at = NOW()
                            WHERE clinic_id = :c AND id = :id
                              AND (name_source IS NULL OR name_source <> 'PATIENT_CONFIRMED')
                            """)
                    .param("n", name)
                    .param("c", clinicId)
                    .param("id", patient.id())
                    .update();
            patient = findPatientByPhone(clinicId, phoneE164).orElse(patient);
        }
        return patient;
    }

    public Optional<PatientRow> findPatientByPhone(UUID clinicId, String phoneE164) {
        return jdbc.sql("""
                        SELECT id, full_name, name_source, opted_out
                        FROM t_patient_master
                        WHERE clinic_id = :c AND phone_e164 = :p
                        """)
                .param("c", clinicId)
                .param("p", phoneE164)
                .query((rs, i) -> new PatientRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("full_name"),
                        rs.getString("name_source"),
                        rs.getBoolean("opted_out")))
                .optional();
    }

    // ---------- audit ----------

    /**
     * Record one staff action in the same transaction as the action
     * itself, so the trail can never claim something that rolled back.
     * Ids, actor and statuses only — {@code detail} must never carry
     * patient names or phone numbers.
     */
    public void recordAudit(ClinicPrincipal actor, UUID appointmentId, AuditEventType eventType,
                            AppointmentStatus fromStatus, AppointmentStatus toStatus,
                            String detail) {
        jdbc.sql("""
                        INSERT INTO t_appointment_audit_event
                            (id, clinic_id, appointment_id, actor_user_id, actor_name,
                             actor_role, event_type, from_status, to_status, detail)
                        VALUES (:id, :c, :a, :actor, :actorName, :role, :type,
                                :from, :to, :detail)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", actor.clinicId())
                .param("a", appointmentId)
                .param("actor", actor.userId())
                .param("actorName", actor.name(), Types.VARCHAR)
                .param("role", actor.role().name())
                .param("type", eventType.name())
                .param("from", fromStatus == null ? null : fromStatus.name(), Types.VARCHAR)
                .param("to", toStatus == null ? null : toStatus.name(), Types.VARCHAR)
                .param("detail", detail, Types.VARCHAR)
                .update();
    }

    /** Full staff-action trail for one appointment, oldest first. */
    public List<AuditEvent> auditTrail(UUID clinicId, UUID appointmentId) {
        return jdbc.sql("""
                        SELECT id, appointment_id, actor_user_id, actor_name, actor_role,
                               event_type, from_status, to_status, detail, created_at
                        FROM t_appointment_audit_event
                        WHERE clinic_id = :c AND appointment_id = :a
                        ORDER BY seq
                        """)
                .param("c", clinicId)
                .param("a", appointmentId)
                .query((rs, i) -> new AuditEvent(
                        rs.getObject("id", UUID.class),
                        rs.getObject("appointment_id", UUID.class),
                        rs.getObject("actor_user_id", UUID.class),
                        rs.getString("actor_name"),
                        rs.getString("actor_role"),
                        AuditEventType.valueOf(rs.getString("event_type")),
                        AppointmentStatus.fromDb(rs.getString("from_status")),
                        AppointmentStatus.fromDb(rs.getString("to_status")),
                        rs.getString("detail"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    // ---------- mappers ----------

    private static AppointmentRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AppointmentRow(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                AppointmentStatus.fromDb(rs.getString("status")),
                AppointmentSource.fromDb(rs.getString("source")),
                (Integer) rs.getObject("queue_position"),
                rs.getString("expected_time_note"),
                rs.getString("notes"),
                rs.getObject("patient_id", UUID.class),
                rs.getString("patient_name"),
                rs.getString("patient_phone"),
                rs.getBoolean("patient_opted_out"),
                rs.getObject("doctor_id", UUID.class),
                rs.getString("doctor_name"),
                rs.getString("specialization"),
                rs.getObject("window_id", UUID.class),
                rs.getString("window_code"),
                rs.getObject("slot_date", LocalDate.class),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("capacity"),
                rs.getInt("booked_count"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static WindowRow mapWindow(ResultSet rs, int rowNum) throws SQLException {
        return new WindowRow(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("doctor_id", UUID.class),
                rs.getString("doctor_name"),
                rs.getString("specialization"),
                rs.getObject("slot_date", LocalDate.class),
                rs.getString("window_code"),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("capacity"),
                rs.getInt("booked_count"),
                rs.getBoolean("is_active"),
                rs.getBoolean("is_available"),
                SlotWindowStatus.fromDb(rs.getString("status")));
    }
}
