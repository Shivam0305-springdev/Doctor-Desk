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

import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.booking.SlotWindowStatus;

@Repository
public class BookingRepository {

    public record SlotWindow(UUID id, UUID doctorId, LocalDate date, String code,
                             LocalTime start, LocalTime end, int capacity, int booked,
                             boolean available, SlotWindowStatus status) {

        /** Compatibility constructor: windows are available unless stated otherwise. */
        public SlotWindow(UUID id, UUID doctorId, LocalDate date, String code,
                          LocalTime start, LocalTime end, int capacity, int booked) {
            this(id, doctorId, date, code, start, end, capacity, booked, true, SlotWindowStatus.AVAILABLE);
        }

        public int seatsLeft() {
            return capacity - booked;
        }

        /** True when the window may take new bookings (seat capacity is checked separately). */
        public boolean acceptsBookings() {
            return available && status != null && status.isAvailable();
        }
    }

    /** State after takeSeat(). */
    public record Taken(int bookedCount, int capacity, LocalDate date, LocalTime start, LocalTime end) {
    }

    public record AppointmentView(UUID id, String doctorName, LocalDate date, LocalTime start, LocalTime end,
                                  int queuePosition, String expectedNote, AppointmentStatus status) {

        /** Compatibility constructor for views of active appointments. */
        public AppointmentView(UUID id, String doctorName, LocalDate date, LocalTime start, LocalTime end,
                               int queuePosition, String expectedNote) {
            this(id, doctorName, date, start, end, queuePosition, expectedNote,
                    AppointmentStatus.BOOKED_EXPECTED);
        }
    }

    /**
     * An affected appointment the patient may still move (issue #17): carries
     * the original doctor (preselected in the reschedule flow) and its
     * specialization (for same-specialization alternatives).
     */
    public record ReschedulableAppointment(UUID id, UUID doctorId, String doctorName,
                                           String specialization, LocalDate date,
                                           LocalTime start, LocalTime end) {
    }

    private static final String ACTIVE_STATUSES =
            " ('" + AppointmentStatus.BOOKED_EXPECTED + "','" + AppointmentStatus.CONFIRMED + "') ";

    /**
     * Patient-cancellable statuses (mirrors {@link AppointmentStatus#isCancellable()}):
     * the active statuses plus {@code RESCHEDULE_REQUIRED}, so a patient can
     * cancel from the doctor-unavailability notice (issue #15). Deliberately
     * not reused for the active/upcoming queries above.
     */
    private static final String CANCELLABLE_STATUSES =
            " ('" + AppointmentStatus.BOOKED_EXPECTED + "','" + AppointmentStatus.CONFIRMED
                    + "','" + AppointmentStatus.RESCHEDULE_REQUIRED + "') ";

    /**
     * Only an affected appointment may be rescheduled from the unavailability
     * notice (issue #17); every other status is a stale/duplicate action.
     */
    private static final String RESCHEDULE_REQUIRED_STATUS =
            " '" + AppointmentStatus.RESCHEDULE_REQUIRED + "' ";

    /** A window takes bookings only when active, available, and in AVAILABLE status (migration V5). */
    private static final String BOOKABLE_WINDOW =
            " is_active = TRUE AND is_available = TRUE AND status = 'AVAILABLE' ";

    private final JdbcClient jdbc;

    public BookingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Patient(UUID id, String fullName, String nameSource) {
        public boolean nameConfirmed() {
            return "PATIENT_CONFIRMED".equals(nameSource) || "STAFF_ENTERED".equals(nameSource);
        }
    }

    // ---------- patients ----------

    /** Resolve patient, capturing WhatsApp profile name only when no name is stored (never overwrites). */
    public Patient resolvePatient(UUID clinicId, String phoneE164, String profileName) {
        String name = profileName == null || profileName.isBlank() ? null : profileName.strip();
        return jdbc.sql("""
                        INSERT INTO t_patient_master (clinic_id, phone_e164, full_name, name_source)
                        VALUES (:c, :p, :n, CASE WHEN :n IS NULL THEN NULL ELSE 'WHATSAPP_PROFILE' END)
                        ON CONFLICT (clinic_id, phone_e164) DO UPDATE SET
                          full_name = COALESCE(t_patient_master.full_name, EXCLUDED.full_name),
                          name_source = CASE WHEN t_patient_master.full_name IS NULL AND EXCLUDED.full_name IS NOT NULL
                                             THEN 'WHATSAPP_PROFILE' ELSE t_patient_master.name_source END,
                          updated_at = NOW()
                        RETURNING id, full_name, name_source
                        """)
                .param("c", clinicId).param("p", phoneE164).param("n", name)
                .query((rs, i) -> new Patient(rs.getObject("id", UUID.class),
                        rs.getString("full_name"), rs.getString("name_source")))
                .single();
    }

    public void confirmPatientName(UUID clinicId, UUID patientId, String fullName) {
        jdbc.sql("""
                        UPDATE t_patient_master SET full_name = :n, name_source = 'PATIENT_CONFIRMED', updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c
                        """).param("n", fullName.strip()).param("id", patientId).param("c", clinicId).update();
    }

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
                        SELECT id, doctor_id, slot_date, window_code, start_time, end_time, capacity, booked_count,
                               is_available, status
                        FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date = :date
                          AND """ + BOOKABLE_WINDOW + """
                          AND booked_count < capacity
                        ORDER BY start_time
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("date", date)
                .query(BookingRepository::mapWindow)
                .list();
    }

    /**
     * Dates in {@code [from, to]} that have at least one bookable window for
     * the doctor (issue #32): active, available, {@code AVAILABLE} status and
     * a free seat. On {@code from} itself (the clinic-local today) a window
     * only counts while it has not ended yet ({@code end_time > nowTime}), so
     * a day whose windows are all in the past is not offered. Soonest first.
     */
    public List<LocalDate> findBookableDates(UUID clinicId, UUID doctorId,
                                             LocalDate from, LocalDate to, LocalTime nowTime) {
        return jdbc.sql("""
                        SELECT DISTINCT slot_date
                        FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d
                          AND slot_date >= :from AND slot_date <= :to
                          AND """ + BOOKABLE_WINDOW + """
                          AND booked_count < capacity
                          AND (slot_date > :from OR end_time > :now)
                        ORDER BY slot_date
                        """)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("from", from)
                .param("to", to)
                .param("now", nowTime)
                .query(LocalDate.class)
                .list();
    }

    public Optional<SlotWindow> findWindow(UUID clinicId, UUID windowId) {
        return jdbc.sql("""
                        SELECT id, doctor_id, slot_date, window_code, start_time, end_time, capacity, booked_count,
                               is_available, status
                        FROM t_slot_windows
                        WHERE id = :w AND clinic_id = :c AND """ + BOOKABLE_WINDOW)
                .param("w", windowId)
                .param("c", clinicId)
                .query(BookingRepository::mapWindow)
                .optional();
    }

    /**
     * Atomic seat lock: capacity check and increment occur in one UPDATE to
     * prevent double booking; a full/inactive/unavailable/wrong-doctor window
     * matches no row and returns {@code Optional.empty()}. The follow-up
     * SELECT reads the row this transaction's UPDATE just locked and
     * incremented, so the queue position is exactly the post-increment count.
     * Written without a Postgres {@code RETURNING} clause (like
     * {@link #cancel}) so the H2 test suite exercises this exact SQL,
     * including the atomic reschedule of issue #17.
     */
    public Optional<Taken> takeSeat(UUID clinicId, UUID doctorId, UUID windowId) {
        int updated = jdbc.sql("""
                        UPDATE t_slot_windows
                        SET booked_count = booked_count + 1, version = version + 1, updated_at = NOW()
                        WHERE id = :w AND clinic_id = :c AND doctor_id = :d
                          AND """ + BOOKABLE_WINDOW + """
                          AND booked_count < capacity
                        """)
                .param("w", windowId)
                .param("c", clinicId)
                .param("d", doctorId)
                .update();
        if (updated == 0) {
            return Optional.empty();
        }
        return jdbc.sql("""
                        SELECT booked_count, capacity, slot_date, start_time, end_time
                        FROM t_slot_windows
                        WHERE id = :w
                        """)
                .param("w", windowId)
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

    /** WhatsApp booking insert: the source is {@link AppointmentSource#WHATSAPP}. */
    public UUID insertAppointment(UUID clinicId, UUID doctorId, UUID patientId, UUID windowId,
                                  int queuePosition, String expectedNote) {
        return insertAppointment(clinicId, doctorId, patientId, windowId, queuePosition,
                expectedNote, AppointmentSource.WHATSAPP);
    }

    /**
     * Insert a booked appointment recording where the booking came from
     * (issue #34, migration V15): WhatsApp chat, a reception walk-in, or
     * a staff portal booking. The seat must already have been taken with
     * {@link #takeSeat} in the same transaction.
     */
    public UUID insertAppointment(UUID clinicId, UUID doctorId, UUID patientId, UUID windowId,
                                  int queuePosition, String expectedNote,
                                  AppointmentSource source) {
        // Id generated here instead of RETURNING the database default, so the
        // H2 test suite exercises this exact SQL (see takeSeat).
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position,
                             expected_time_note, status, source)
                        VALUES (:id, :c, :d, :p, :w, :q, :n, :status, :source)
                        """)
                .param("id", id)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("p", patientId)
                .param("w", windowId)
                .param("q", queuePosition)
                .param("n", expectedNote)
                .param("status", AppointmentStatus.BOOKED_EXPECTED.name())
                .param("source", (source == null ? AppointmentSource.WHATSAPP : source).name())
                .update();
        return id;
    }

    /**
     * Like {@link #hasActiveAppointment}, ignoring one appointment: the
     * portal reschedule check (issue #34), where the appointment being
     * moved is itself active on the target doctor/day and must not block
     * its own move. Another active appointment that day still blocks it.
     */
    public boolean hasActiveAppointmentExcluding(UUID patientId, UUID doctorId, LocalDate date,
                                                 UUID excludeAppointmentId) {
        Integer n = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        WHERE a.patient_id = :p AND a.doctor_id = :d AND w.slot_date = :date
                          AND a.id <> :exclude
                          AND a.status IN """ + ACTIVE_STATUSES)
                .param("p", patientId)
                .param("d", doctorId)
                .param("date", date)
                .param("exclude", excludeAppointmentId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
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

    /**
     * The patient's affected appointment, if it may still be rescheduled
     * (issue #17). Empty for a stale/duplicate {@code resched_<id>} tap:
     * already rescheduled or cancelled, completed, no-show, overflow-review,
     * still merely booked, another patient's, another clinic's, or unknown.
     */
    public Optional<ReschedulableAppointment> findRescheduleRequired(UUID clinicId, UUID patientId,
                                                                     UUID appointmentId) {
        return jdbc.sql("""
                        SELECT a.id, a.doctor_id, d.name AS doctor_name, d.specialization,
                               w.slot_date, w.start_time, w.end_time
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        JOIN t_doctor_master d ON d.id = a.doctor_id
                        WHERE a.id = :a AND a.clinic_id = :c AND a.patient_id = :p
                          AND a.status = """ + RESCHEDULE_REQUIRED_STATUS)
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .query((rs, i) -> new ReschedulableAppointment(
                        rs.getObject("id", UUID.class),
                        rs.getObject("doctor_id", UUID.class),
                        rs.getString("doctor_name"),
                        rs.getString("specialization"),
                        rs.getObject("slot_date", LocalDate.class),
                        rs.getObject("start_time", LocalTime.class),
                        rs.getObject("end_time", LocalTime.class)))
                .optional();
    }

    /**
     * Lock the affected appointment row for the reschedule transaction and
     * return the window holding its seat (issue #17). Empty when the
     * appointment is no longer {@code RESCHEDULE_REQUIRED} for this
     * patient/clinic, so the caller rejects the stale action before booking
     * anything. The lock is held until the caller's transaction ends, which
     * is what makes the replacement booking and the original cancellation
     * atomic against a concurrent cancel/reschedule of the same appointment.
     */
    public Optional<UUID> lockRescheduleRequiredWindow(UUID clinicId, UUID patientId, UUID appointmentId) {
        return jdbc.sql("""
                        SELECT slot_window_id
                        FROM t_appointment_master
                        WHERE id = :a AND clinic_id = :c AND patient_id = :p
                          AND status = """ + RESCHEDULE_REQUIRED_STATUS + """
                        FOR UPDATE
                        """)
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Cancel the locked affected appointment and return its seat exactly
     * once (issue #17). The status guard is the exactly-once mechanism, as in
     * {@link #cancel}: the seat is decremented only when this call's UPDATE
     * actually moves the appointment from {@code RESCHEDULE_REQUIRED} to
     * {@code CANCELLED}; a duplicate/stale action matches no row, changes
     * nothing, and returns {@code false}. Called by the reschedule service
     * only after the replacement seat has been taken, inside the same
     * transaction, so both commit or both roll back.
     */
    public boolean cancelRescheduleRequired(UUID clinicId, UUID patientId, UUID appointmentId,
                                            UUID originalWindowId) {
        int updated = jdbc.sql("""
                        UPDATE t_appointment_master
                        SET status = :cancelled, updated_at = NOW()
                        WHERE id = :a AND clinic_id = :c AND patient_id = :p
                          AND slot_window_id = :w
                          AND status = """ + RESCHEDULE_REQUIRED_STATUS)
                .param("cancelled", AppointmentStatus.CANCELLED.name())
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .param("w", originalWindowId)
                .update();
        if (updated == 0) {
            return false;
        }
        returnSeat(originalWindowId);
        return true;
    }

    /**
     * Hand a seat taken by {@link #takeSeat} back to its window. Used by the
     * reschedule flow when the original appointment turns out stale after the
     * replacement seat was taken, so no seat is leaked.
     */
    public void releaseSeat(UUID windowId) {
        returnSeat(windowId);
    }

    private void returnSeat(UUID windowId) {
        jdbc.sql("""
                        UPDATE t_slot_windows
                        SET booked_count = GREATEST(booked_count - 1, 0), version = version + 1, updated_at = NOW()
                        WHERE id = :w
                        """)
                .param("w", windowId)
                .update();
    }

    /**
     * Cancel the appointment and restore the window seat in the same transaction.
     *
     * <p>The status guard is the exactly-once mechanism: the appointment row
     * is locked ({@code FOR UPDATE}) and the seat is returned only when this
     * call's guarded UPDATE actually moves the appointment out of a
     * cancellable status, so a duplicate or stale button tap (already
     * cancelled, completed, no-show, overflow-review, another patient's or
     * another clinic's appointment) matches no row, changes nothing, and
     * returns {@code false} for the stale reply. Written without a Postgres
     * {@code RETURNING} clause so the H2 test suite exercises this exact SQL.
     */
    @Transactional
    public boolean cancel(UUID clinicId, UUID patientId, UUID appointmentId) {
        Optional<UUID> windowId = jdbc.sql("""
                        SELECT slot_window_id
                        FROM t_appointment_master
                        WHERE id = :a AND clinic_id = :c AND patient_id = :p
                          AND status IN """ + CANCELLABLE_STATUSES + """
                        FOR UPDATE
                        """)
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .query(UUID.class)
                .optional();
        if (windowId.isEmpty()) {
            return false;
        }

        int updated = jdbc.sql("""
                        UPDATE t_appointment_master
                        SET status = :cancelled, updated_at = NOW()
                        WHERE id = :a AND clinic_id = :c AND patient_id = :p
                          AND status IN """ + CANCELLABLE_STATUSES)
                .param("cancelled", AppointmentStatus.CANCELLED.name())
                .param("a", appointmentId)
                .param("c", clinicId)
                .param("p", patientId)
                .update();
        if (updated == 0) {
            return false; // Lost a race with another cancellation; seat already returned there.
        }

        returnSeat(windowId.get());
        return true;
    }

    // ---------- mappers ----------

    private static final String APPT_SELECT = """
            SELECT a.id, d.name AS doctor_name, w.slot_date, w.start_time, w.end_time,
                   a.queue_position, a.expected_time_note, a.status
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
                rs.getInt("booked_count"),
                rs.getBoolean("is_available"),
                SlotWindowStatus.fromDb(rs.getString("status")));
    }

    private static AppointmentView mapAppointment(ResultSet rs, int rowNum) throws SQLException {
        return new AppointmentView(
                rs.getObject("id", UUID.class),
                rs.getString("doctor_name"),
                rs.getObject("slot_date", LocalDate.class),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("queue_position"),
                rs.getString("expected_time_note"),
                AppointmentStatus.fromDb(rs.getString("status")));
    }
}
