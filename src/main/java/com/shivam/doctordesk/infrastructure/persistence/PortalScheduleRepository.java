package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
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
 * Persistence for the clinic-portal doctor/schedule/slot API (issue #35):
 * doctor master rows including {@code consult_mins} and the active flag
 * (the booking-path {@link ClinicRepository.Doctor} stays the minimal
 * active-only view), generated slot windows with booked/capacity for the
 * portal, guarded slot capacity/close updates, the live bookings sitting
 * in a doctor's future windows (template-change impact preview and
 * close-window warnings), and the clinic {@code slot_duration_mins}
 * default. Every query is clinic-scoped; the clinic id always comes from
 * the JWT principal, never from a portal client.
 */
@Repository
public class PortalScheduleRepository {

    /** A doctor master row as the portal sees it, active or not. */
    public record PortalDoctor(UUID id, UUID clinicId, String name, String specialization,
                               int consultMins, boolean active,
                               Instant createdAt, Instant updatedAt) {
    }

    /** One generated slot window with its booked/capacity state. */
    public record PortalSlot(UUID id, UUID clinicId, UUID doctorId, String doctorName,
                             int consultMins, LocalDate date, String windowCode,
                             LocalTime start, LocalTime end, int capacity, int bookedCount,
                             boolean active, boolean available, String status,
                             UUID scheduleTemplateId, boolean manualOverride,
                             boolean hasLiveAppointment) {

        /** True when a patient holds a seat: generation/staff edits must not silently break it. */
        public boolean isBooked() {
            return bookedCount > 0 || hasLiveAppointment;
        }

        public int seatsLeft() {
            return Math.max(0, capacity - bookedCount);
        }

        public boolean bookable() {
            return active && available && "AVAILABLE".equals(status) && seatsLeft() > 0;
        }
    }

    /** A live (not cancelled/completed/no-show) booking in a slot window. */
    public record LiveBooking(UUID appointmentId, UUID windowId, LocalDate date,
                              String windowCode, LocalTime windowStart, LocalTime windowEnd,
                              String patientName, String patientPhone, String status,
                              Integer queuePosition) {
    }

    private static final String LIVE_STATUSES =
            "('BOOKED_EXPECTED', 'CONFIRMED', 'RESCHEDULE_REQUIRED', 'OVERFLOW_REVIEW')";

    private static final String DOCTOR_SELECT = """
            SELECT id, clinic_id, name, specialization, consult_mins, is_active,
                   created_at, updated_at
            FROM t_doctor_master
            """;

    private static final String SLOT_SELECT = """
            SELECT w.id, w.clinic_id, w.doctor_id, d.name AS doctor_name,
                   d.consult_mins, w.slot_date, w.window_code, w.start_time, w.end_time,
                   w.capacity, w.booked_count, w.is_active, w.is_available, w.status,
                   w.schedule_template_id, w.manual_override,
                   EXISTS (SELECT 1 FROM t_appointment_master a
                           WHERE a.slot_window_id = w.id AND a.status IN %s)
                       AS has_live_appointment
            FROM t_slot_windows w
            JOIN t_doctor_master d ON d.id = w.doctor_id
            """.formatted(LIVE_STATUSES);

    private final JdbcClient jdbc;

    public PortalScheduleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- doctors ----------

    public PortalDoctor insertDoctor(UUID clinicId, String name, String specialization,
                                     int consultMins, boolean active) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_doctor_master
                            (id, clinic_id, name, specialization, consult_mins, is_active)
                        VALUES (:id, :c, :name, :spec, :consult, :active)
                        """)
                .param("id", id)
                .param("c", clinicId)
                .param("name", name)
                .param("spec", specialization, Types.VARCHAR)
                .param("consult", consultMins)
                .param("active", active)
                .update();
        return findDoctor(clinicId, id).orElseThrow(
                () -> new IllegalStateException("inserted doctor " + id + " not found"));
    }

    /** Doctors of the clinic (optionally active only), name order. */
    public List<PortalDoctor> listDoctors(UUID clinicId, boolean activeOnly) {
        return jdbc.sql(DOCTOR_SELECT + """
                        WHERE clinic_id = :c AND (:activeOnly = FALSE OR is_active = TRUE)
                        ORDER BY name, created_at
                        """)
                .param("c", clinicId)
                .param("activeOnly", activeOnly)
                .query(PortalScheduleRepository::mapDoctor)
                .list();
    }

    /** One doctor of the clinic, active or not; empty for another clinic's id. */
    public Optional<PortalDoctor> findDoctor(UUID clinicId, UUID doctorId) {
        Objects.requireNonNull(doctorId, "doctorId");
        return jdbc.sql(DOCTOR_SELECT + "WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId)
                .param("id", doctorId)
                .query(PortalScheduleRepository::mapDoctor)
                .optional();
    }

    /** Full replacement of the editable doctor fields; clinic never moves. */
    public boolean updateDoctor(PortalDoctor doctor) {
        int updated = jdbc.sql("""
                        UPDATE t_doctor_master
                        SET name = :name, specialization = :spec, consult_mins = :consult,
                            is_active = :active, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c
                        """)
                .param("name", doctor.name())
                .param("spec", doctor.specialization(), Types.VARCHAR)
                .param("consult", doctor.consultMins())
                .param("active", doctor.active())
                .param("id", doctor.id())
                .param("c", doctor.clinicId())
                .update();
        return updated > 0;
    }

    /** Persists a new consult length (schedule PUT carrying {@code consultMins}). */
    public boolean updateConsultMins(UUID clinicId, UUID doctorId, int consultMins) {
        int updated = jdbc.sql("""
                        UPDATE t_doctor_master
                        SET consult_mins = :consult, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c
                        """)
                .param("consult", consultMins)
                .param("id", doctorId)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    // ---------- clinic settings ----------

    /** Updates the clinic default slot length; false when the clinic is gone. */
    public boolean updateClinicSlotDurationMins(UUID clinicId, int slotDurationMins) {
        int updated = jdbc.sql("""
                        UPDATE t_clinic_master
                        SET slot_duration_mins = :mins, updated_at = NOW()
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("mins", slotDurationMins)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    public boolean updateClinicName(UUID clinicId, String name) {
        int updated = jdbc.sql("""
                        UPDATE t_clinic_master
                        SET name = :name, updated_at = NOW()
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("name", name)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    // ---------- slots ----------

    /**
     * Slot windows of the clinic in a date range, optionally one doctor,
     * date/start order. Cancelled/blocked windows are included so staff
     * see the whole picture; {@code status} says which are bookable.
     */
    public List<PortalSlot> listSlots(UUID clinicId, UUID doctorId, LocalDate from, LocalDate to) {
        return jdbc.sql(SLOT_SELECT + """
                        WHERE w.clinic_id = :c
                          AND (:d IS NULL OR w.doctor_id = :d)
                          AND w.slot_date >= :from AND w.slot_date <= :to
                        ORDER BY w.slot_date, w.start_time, d.name, w.window_code
                        """)
                .param("c", clinicId)
                .param("d", doctorId, Types.OTHER)
                .param("from", from)
                .param("to", to)
                .query(PortalScheduleRepository::mapSlot)
                .list();
    }

    /** One slot window of the clinic; empty for another clinic's id. */
    public Optional<PortalSlot> findSlot(UUID clinicId, UUID slotId) {
        Objects.requireNonNull(slotId, "slotId");
        return jdbc.sql(SLOT_SELECT + "WHERE w.clinic_id = :c AND w.id = :id")
                .param("c", clinicId)
                .param("id", slotId)
                .query(PortalScheduleRepository::mapSlot)
                .optional();
    }

    /**
     * Staff capacity override for one window. The guard lives in SQL
     * ({@code booked_count <= capacity}) so a booking racing the shrink
     * can never leave the window over capacity; the window is marked
     * {@code manual_override} so template generation stops reconciling
     * it back. Returns false when the guard rejected the update.
     */
    public boolean updateSlotCapacity(UUID clinicId, UUID slotId, int capacity) {
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET capacity = :capacity, manual_override = TRUE,
                            version = version + 1, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c AND booked_count <= :capacity
                        """)
                .param("capacity", capacity)
                .param("id", slotId)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    /**
     * Staff close/reopen of one window. Closing keeps the row (and its
     * bookings) but stops new bookings ({@code BLOCKED}); reopening
     * makes it bookable again. Either way the window becomes a manual
     * override so generation does not undo the staff decision.
     */
    public boolean setSlotClosed(UUID clinicId, UUID slotId, boolean closed) {
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET is_active = :open, is_available = :open,
                            status = :status, manual_override = TRUE,
                            version = version + 1, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c
                        """)
                .param("open", !closed)
                .param("status", closed ? "BLOCKED" : "AVAILABLE")
                .param("id", slotId)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    /**
     * Hands a staff-closed, unbooked window back to the template:
     * bookable again with the override cleared, so the next generation
     * reconcile restores template times/capacity. Guarded in SQL to
     * unbooked windows with no live appointment, so it can never
     * resurrect a window patients are booked into. (Generation itself
     * never unblocks a BLOCKED window — that protects unavailability
     * blocks — so the explicit staff reset does it here, after the
     * caller checks no open unavailability covers the window.)
     */
    public boolean reopenSlotToTemplate(UUID clinicId, UUID slotId) {
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET is_active = TRUE, is_available = TRUE, status = 'AVAILABLE',
                            manual_override = FALSE,
                            version = version + 1, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c AND booked_count = 0
                          AND NOT EXISTS (SELECT 1 FROM t_appointment_master a
                                          WHERE a.slot_window_id = t_slot_windows.id
                                            AND a.status IN %s)
                        """.formatted(LIVE_STATUSES))
                .param("id", slotId)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    /** Hands a manually overridden window back to template generation. */
    public boolean clearSlotManualOverride(UUID clinicId, UUID slotId) {
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET manual_override = FALSE, version = version + 1, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c
                        """)
                .param("id", slotId)
                .param("c", clinicId)
                .update();
        return updated > 0;
    }

    // ---------- live bookings (impact preview / warnings) ----------

    /** Live bookings of one doctor in a date range, soonest first. */
    public List<LiveBooking> liveBookings(UUID clinicId, UUID doctorId,
                                          LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT a.id AS appointment_id, a.slot_window_id, w.slot_date,
                               w.window_code, w.start_time, w.end_time,
                               p.full_name AS patient_name, p.phone_e164 AS patient_phone,
                               a.status, a.queue_position
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        JOIN t_patient_master p ON p.id = a.patient_id
                        WHERE a.clinic_id = :c AND a.doctor_id = :d
                          AND w.slot_date >= :from AND w.slot_date <= :to
                          AND a.status IN %s
                        ORDER BY w.slot_date, w.start_time, a.queue_position, a.created_at
                        """.formatted(LIVE_STATUSES))
                .param("c", clinicId)
                .param("d", doctorId)
                .param("from", from)
                .param("to", to)
                .query(PortalScheduleRepository::mapLiveBooking)
                .list();
    }

    /** Live bookings sitting in one window. */
    public List<LiveBooking> liveBookingsInWindow(UUID clinicId, UUID slotId) {
        return jdbc.sql("""
                        SELECT a.id AS appointment_id, a.slot_window_id, w.slot_date,
                               w.window_code, w.start_time, w.end_time,
                               p.full_name AS patient_name, p.phone_e164 AS patient_phone,
                               a.status, a.queue_position
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        JOIN t_patient_master p ON p.id = a.patient_id
                        WHERE a.clinic_id = :c AND a.slot_window_id = :id
                          AND a.status IN %s
                        ORDER BY a.queue_position, a.created_at
                        """.formatted(LIVE_STATUSES))
                .param("c", clinicId)
                .param("id", slotId)
                .query(PortalScheduleRepository::mapLiveBooking)
                .list();
    }

    // ---------- mappers ----------

    private static PortalDoctor mapDoctor(ResultSet rs, int rowNum) throws SQLException {
        return new PortalDoctor(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getString("name"),
                rs.getString("specialization"),
                rs.getInt("consult_mins"),
                rs.getBoolean("is_active"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static PortalSlot mapSlot(ResultSet rs, int rowNum) throws SQLException {
        return new PortalSlot(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("doctor_id", UUID.class),
                rs.getString("doctor_name"),
                rs.getInt("consult_mins"),
                rs.getObject("slot_date", LocalDate.class),
                rs.getString("window_code"),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("capacity"),
                rs.getInt("booked_count"),
                rs.getBoolean("is_active"),
                rs.getBoolean("is_available"),
                rs.getString("status"),
                rs.getObject("schedule_template_id", UUID.class),
                rs.getBoolean("manual_override"),
                rs.getBoolean("has_live_appointment"));
    }

    private static LiveBooking mapLiveBooking(ResultSet rs, int rowNum) throws SQLException {
        int queue = rs.getInt("queue_position");
        return new LiveBooking(
                rs.getObject("appointment_id", UUID.class),
                rs.getObject("slot_window_id", UUID.class),
                rs.getObject("slot_date", LocalDate.class),
                rs.getString("window_code"),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getString("patient_name"),
                rs.getString("patient_phone"),
                rs.getString("status"),
                rs.wasNull() ? null : queue);
    }
}
