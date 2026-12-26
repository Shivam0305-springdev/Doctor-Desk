package com.shivam.doctordesk.infrastructure.persistence;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Write side of {@code t_slot_windows} for daily slot generation (issue
 * #22). Reading and booking windows stays in {@link BookingRepository};
 * this repository only creates windows, and only when they are absent.
 */
@Repository
public class SlotWindowRepository {

    private final JdbcClient jdbc;

    public SlotWindowRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
                                  LocalTime start, LocalTime end, int capacity) {
        Objects.requireNonNull(clinicId, "clinicId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(date, "date");
        Objects.requireNonNull(windowCode, "windowCode");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        int inserted = jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count, is_active, is_available, status)
                        SELECT CAST(:id AS UUID), CAST(:c AS UUID), CAST(:d AS UUID),
                               CAST(:date AS DATE), CAST(:code AS VARCHAR),
                               CAST(:start AS TIME), CAST(:end AS TIME), CAST(:capacity AS INT),
                               0, TRUE, TRUE, 'AVAILABLE'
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
                .update();
        return inserted > 0;
    }
}
