package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class BookingRepository {

    public record SlotWindow(UUID id, UUID doctorId, LocalDate date, String code,
                             LocalTime start, LocalTime end, int capacity, int booked) {
        public int seatsLeft() {
            return capacity - booked;
        }
    }

    /** State after takeSeat(). */
    public record Taken(int bookedCount, int capacity, LocalDate date, LocalTime start, LocalTime end) {
    }

    public record AppointmentView(UUID id, String doctorName, LocalDate date, LocalTime start, LocalTime end,
                                  int queuePosition, String expectedNote) {
    }

    private static final String ACTIVE_STATUSES = " ('BOOKED_EXPECTED','CONFIRMED') ";

    private final JdbcClient jdbc;

    public BookingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- patients ----------

    public UUID upsertPatient(UUID clinicId, String phoneE164) {
        return jdbc.sql("""
                        INSERT INTO t_patient_master (clinic_id, phone_e164)
                        VALUES (:c, :p)
                        ON CONFLICT (clinic_id, phone_e164) DO UPDATE SET updated_at = NOW()
                        RETURNING id
                        """)
                .param("c", clinicId)
                .param("p", phoneE164)
                .query(UUID.class)
                .single();
    }

    // ---------- windows ----------

    public List<SlotWindow> findOpenWindows(UUID clinicId, UUID doctorId, LocalDate date) {
        return jdbc.sql("""
                        SELECT id, doctor_id, slot_date, window_code, start_time, end_time, capacity, booked_count
                        FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date = :date
                          AND is_active = TRUE AND booked_count < capacity
                        ORDER BY start_time
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("date", date)
                .query(BookingRepository::mapWindow)
                .list();
    }

    public Optional<SlotWindow> findWindow(UUID clinicId, UUID windowId) {
        return jdbc.sql("""
                        SELECT id, doctor_id, slot_date, window_code, start_time, end_time, capacity, booked_count
                        FROM t_slot_windows
                        WHERE id = :w AND clinic_id = :c AND is_active = TRUE
                        """)
                .param("w", windowId)
                .param("c", clinicId)
                .query(BookingRepository::mapWindow)
                .optional();
    }

    /**
     * Atomic seat lock: capacity check and increment occur in one UPDATE to prevent double booking.
     * Row na mile (window full/inactive/galat) to Optional.empty().
     */
    public Optional<Taken> takeSeat(UUID clinicId, UUID doctorId, UUID windowId) {
        return jdbc.sql("""
                        UPDATE t_slot_windows
                        SET booked_count = booked_count + 1, version = version + 1, updated_at = NOW()
                        WHERE id = :w AND clinic_id = :c AND doctor_id = :d
                          AND is_active = TRUE AND booked_count < capacity
                        RETURNING booked_count, capacity, slot_date, start_time, end_time
                        """)
                .param("w", windowId)
                .param("c", clinicId)
                .param("d", doctorId)
                .query((rs, i) -> new Taken(
                        rs.getInt("booked_count"),
                        rs.getInt("capacity"),
                        rs.getObject("slot_date", LocalDate.class),
                        rs.getObject("start_time", LocalTime.class),
                        rs.getObject("end_time", LocalTime.class)))
                .optional();
    }

    // ---------- appointments ----------

    public boolean hasActiveAppointment(UUID patientId, UUID doctorId, LocalDate date) {
        Integer n = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        WHERE a.patient_id = :p AND a.doctor_id = :d AND w.slot_date = :date
                          AND a.status IN """ + ACTIVE_STATUSES)
                .param("p", patientId)
                .param("d", doctorId)
                .param("date", date)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    public UUID insertAppointment(UUID clinicId, UUID doctorId, UUID patientId, UUID windowId,
                                  int queuePosition, String expectedNote) {
        return jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (clinic_id, doctor_id, patient_id, slot_window_id, queue_position, expected_time_note, status)
                        VALUES (:c, :d, :p, :w, :q, :n, 'BOOKED_EXPECTED')
                        RETURNING id
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("p", patientId)
                .param("w", windowId)
                .param("q", queuePosition)
                .param("n", expectedNote)
                .query(UUID.class)
                .single();
    }

    public List<AppointmentView> upcomingForPatient(UUID clinicId, UUID patientId, LocalDate today) {
        return jdbc.sql(APPT_SELECT + """
                        WHERE a.clinic_id = :c AND a.patient_id = :p
                          AND a.status IN """ + ACTIVE_STATUSES + """
                          AND w.slot_date >= :today
                        ORDER BY w.slot_date, w.start_time
                        LIMIT 10
                        """)
                .param("c", clinicId)
                .param("p", patientId)
                .param("today", today)
                .query(BookingRepository::mapAppointment)
                .list();
    }

    public Optional<AppointmentView> findActiveAppointment(UUID clinicId, UUID patientId, UUID appointmentId) {
        return jdbc.sql(APPT_SELECT + """
                        WHERE a.id = :a AND a.clinic_id = :c AND a.patient_id = :p
                          AND a.status IN """ + ACTIVE_STATUSES)
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .query(BookingRepository::mapAppointment)
                .optional();
    }

    /** Cancel the appointment and restore the window seat in the same transaction. */
    @Transactional
    public boolean cancel(UUID clinicId, UUID patientId, UUID appointmentId) {
        Optional<UUID> windowId = jdbc.sql("""
                        UPDATE t_appointment_master
                        SET status = 'CANCELLED', updated_at = NOW()
                        WHERE id = :a AND clinic_id = :c AND patient_id = :p
                          AND status IN """ + ACTIVE_STATUSES + """
                        RETURNING slot_window_id
                        """)
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .query(UUID.class)
                .optional();

        windowId.ifPresent(w -> jdbc.sql("""
                        UPDATE t_slot_windows
                        SET booked_count = GREATEST(booked_count - 1, 0), version = version + 1, updated_at = NOW()
                        WHERE id = :w
                        """)
                .param("w", w)
                .update());
        return windowId.isPresent();
    }

    // ---------- mappers ----------

    private static final String APPT_SELECT = """
            SELECT a.id, d.name AS doctor_name, w.slot_date, w.start_time, w.end_time,
                   a.queue_position, a.expected_time_note
            FROM t_appointment_master a
            JOIN t_slot_windows w ON w.id = a.slot_window_id
            JOIN t_doctor_master d ON d.id = a.doctor_id
            """;

    private static SlotWindow mapWindow(ResultSet rs, int rowNum) throws SQLException {
        return new SlotWindow(
                rs.getObject("id", UUID.class),
                rs.getObject("doctor_id", UUID.class),
                rs.getObject("slot_date", LocalDate.class),
                rs.getString("window_code"),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("capacity"),
                rs.getInt("booked_count"));
    }

    private static AppointmentView mapAppointment(ResultSet rs, int rowNum) throws SQLException {
        return new AppointmentView(
                rs.getObject("id", UUID.class),
                rs.getString("doctor_name"),
                rs.getObject("slot_date", LocalDate.class),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("queue_position"),
                rs.getString("expected_time_note"));
    }
}
