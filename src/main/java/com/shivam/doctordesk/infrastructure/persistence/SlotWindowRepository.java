package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Write side of {@code t_slot_windows} for daily slot generation (issue
 * #22) and schedule-template reconciliation (issue #32). Reading and booking
 * windows stays in {@link BookingRepository}; this repository creates
 * windows only when they are absent, and updates/cancels existing windows
 * only while they are unbooked.
 *
 * <p>"Unbooked" is enforced in SQL, not just by the caller: every update
 * below requires {@code booked_count = 0} and no live appointment
 * (BOOKED_EXPECTED / CONFIRMED / RESCHEDULE_REQUIRED / OVERFLOW_REVIEW)
 * pointing at the window, so a booking racing a template edit can never be
 * modified or cancelled by generation.
 */
@Repository
public class SlotWindowRepository {

    /**
     * A slot window as generation/reconciliation sees it, including the
     * template that generated it (null for seed/manual windows, migration
     * V11) and whether a live appointment holds a seat in it.
     */
    public record GeneratedWindow(UUID id, UUID clinicId, UUID doctorId, LocalDate date,
                                  String windowCode, LocalTime start, LocalTime end,
                                  int capacity, int bookedCount, boolean active,
                                  boolean available, String status, UUID scheduleTemplateId,
                                  boolean hasLiveAppointment, boolean manualOverride) {

        /** True when generation must leave this window exactly as it is. */
        public boolean isBooked() {
            return bookedCount > 0 || hasLiveAppointment;
        }
    }

    private static final String LIVE_APPOINTMENT = """
            EXISTS (SELECT 1 FROM t_appointment_master a
                    WHERE a.slot_window_id = t_slot_windows.id
                      AND a.status IN ('BOOKED_EXPECTED', 'CONFIRMED',
                                       'RESCHEDULE_REQUIRED', 'OVERFLOW_REVIEW'))
            """;

    private final JdbcClient jdbc;

    public SlotWindowRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Insert-if-absent without a generating template (issue #22 callers). */
    public boolean insertIfAbsent(UUID clinicId, UUID doctorId, LocalDate date, String windowCode,
                                  LocalTime start, LocalTime end, int capacity) {
        return insertIfAbsent(clinicId, doctorId, date, windowCode, start, end, capacity, null);
    }

    /**
     * Inserts one bookable window ({@code booked_count} 0, active, available,
     * status {@code AVAILABLE}) unless a window with the same
     * {@code (clinic_id, doctor_id, slot_date, window_code)} already exists.
     * An existing window is left completely untouched whatever its state, so
     * generation can never reset bookings or reactivate a blocked window.
     * Returns true when this call inserted the window.
     *
     * <p>The insert-if-absent is a single statement rather than
     * {@code ON CONFLICT DO NOTHING} so the same SQL runs on PostgreSQL and
     * on the H2 (PostgreSQL mode) test database, which does not support
     * {@code ON CONFLICT}; the casts keep PostgreSQL from having to infer
     * parameter types in the {@code SELECT} list. The
     * {@code uq_slot_window} unique constraint remains the final guard: two
     * generators racing the same new window cannot both insert it, and the
     * loser fails its transaction and can simply be retried, at which point
     * the window is reported as existing.
     */
    public boolean insertIfAbsent(UUID clinicId, UUID doctorId, LocalDate date, String windowCode,
                                  LocalTime start, LocalTime end, int capacity,
                                  UUID scheduleTemplateId) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(date, "date");
        Objects.requireNonNull(windowCode, "windowCode");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        int inserted = jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count, is_active, is_available, status,
                             schedule_template_id)
                        SELECT CAST(:id AS UUID), CAST(:c AS UUID), CAST(:d AS UUID),
                               CAST(:date AS DATE), CAST(:code AS VARCHAR),
                               CAST(:start AS TIME), CAST(:end AS TIME), CAST(:capacity AS INT),
                               0, TRUE, TRUE, 'AVAILABLE', CAST(:template AS UUID)
                        WHERE NOT EXISTS (
                            SELECT 1 FROM t_slot_windows
                            WHERE clinic_id = :c AND doctor_id = :d
                              AND slot_date = :date AND window_code = :code)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", clinicId)
                .param("d", doctorId)
                .param("date", date)
                .param("code", windowCode)
                .param("start", start)
                .param("end", end)
                .param("capacity", capacity)
                .param("template", scheduleTemplateId, Types.OTHER)
                .update();
        return inserted > 0;
    }

    /** Every window of one doctor in a date range, any state, start order. */
    public List<GeneratedWindow> findForDoctorInRange(UUID clinicId, UUID doctorId,
                                                      LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                               capacity, booked_count, is_active, is_available, status,
                               schedule_template_id, manual_override,
                               """ + LIVE_APPOINTMENT + """
                               AS has_live_appointment
                        FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d
                          AND slot_date >= :from AND slot_date <= :to
                        ORDER BY slot_date, start_time, window_code
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("from", from)
                .param("to", to)
                .query(SlotWindowRepository::mapWindow)
                .list();
    }

    /**
     * Applies a template change to one existing window: new times/capacity,
     * template link, and back to bookable (this is also how a window an
     * earlier template removal cancelled becomes bookable again when the
     * template returns). Only an unbooked window can match; the caller
     * additionally never passes a window blocked by unavailability, so this
     * cannot resurrect one. Returns true when the window was updated.
     */
    public boolean updateUnbookedWindow(UUID windowId, UUID scheduleTemplateId,
                                        LocalTime start, LocalTime end, int capacity) {
        Objects.requireNonNull(windowId, "windowId");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET start_time = :start, end_time = :end, capacity = :capacity,
                            schedule_template_id = :template,
                            is_active = TRUE, is_available = TRUE, status = 'AVAILABLE',
                            version = version + 1, updated_at = NOW()
                        WHERE id = :id AND booked_count = 0 AND manual_override = FALSE
                        """ + "AND NOT " + LIVE_APPOINTMENT)
                .param("start", start)
                .param("end", end)
                .param("capacity", capacity)
                .param("template", scheduleTemplateId, Types.OTHER)
                .param("id", windowId)
                .update();
        return updated > 0;
    }

    /**
     * Cancels one generated window that is no longer wanted (template
     * removed/deactivated, holiday, unavailable range): unbookable with
     * status {@code CANCELLED}, which distinguishes it from an
     * unavailability {@code BLOCKED} window and lets a later template
     * restore reactivate it via {@link #updateUnbookedWindow}. Only an
     * unbooked, currently-available window can match, so blocked and booked
     * windows keep their state. Returns true when the window was cancelled.
     */
    public boolean cancelUnbookedWindow(UUID windowId) {
        Objects.requireNonNull(windowId, "windowId");
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET is_active = FALSE, is_available = FALSE, status = 'CANCELLED',
                            version = version + 1, updated_at = NOW()
                        WHERE id = :id AND booked_count = 0 AND manual_override = FALSE
                          AND is_active = TRUE AND is_available = TRUE AND status = 'AVAILABLE'
                          """ + "AND NOT " + LIVE_APPOINTMENT)
                .param("id", windowId)
                .update();
        return updated > 0;
    }

    /**
     * Cancels every template-generated unbooked window of a doctor from a
     * date onwards; used when the doctor is no longer active in the clinic.
     * Returns how many windows were cancelled.
     */
    public int cancelGeneratedUnbookedFrom(UUID clinicId, UUID doctorId, LocalDate from) {
        return jdbc.sql("""
                        UPDATE t_slot_windows
                        SET is_active = FALSE, is_available = FALSE, status = 'CANCELLED',
                            version = version + 1, updated_at = NOW()
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date >= :from
                          AND schedule_template_id IS NOT NULL
                          AND booked_count = 0 AND manual_override = FALSE
                          AND is_active = TRUE AND is_available = TRUE AND status = 'AVAILABLE'
                          """ + "AND NOT " + LIVE_APPOINTMENT)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("from", from)
                .update();
    }

    /** Furthest date with a template-generated window for the doctor, if any. */
    public Optional<LocalDate> maxGeneratedDate(UUID clinicId, UUID doctorId, LocalDate from) {
        return jdbc.sql("""
                        SELECT MAX(slot_date) FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date >= :from
                          AND schedule_template_id IS NOT NULL
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("from", from)
                .query(LocalDate.class)
                .optional();
    }

    /** Doctors of the clinic with template-generated windows from a date onwards. */
    public List<UUID> doctorIdsWithGeneratedWindows(UUID clinicId, LocalDate from) {
        return jdbc.sql("""
                        SELECT DISTINCT doctor_id FROM t_slot_windows
                        WHERE clinic_id = :c AND slot_date >= :from
                          AND schedule_template_id IS NOT NULL
                        """)
                .param("c", clinicId)
                .param("from", from)
                .query(UUID.class)
                .list();
    }

    private static GeneratedWindow mapWindow(ResultSet rs, int rowNum) throws SQLException {
        return new GeneratedWindow(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("doctor_id", UUID.class),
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
                rs.getBoolean("has_live_appointment"),
                rs.getBoolean("manual_override"));
    }
}
