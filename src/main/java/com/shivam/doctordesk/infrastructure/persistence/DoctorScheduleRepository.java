package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Persistence for recurring doctor schedule templates and clinic holidays
 * (issue #32, migration V11). Follows the existing JdbcClient + record
 * pattern; validation of overlaps and effective ranges lives in
 * {@code DoctorScheduleService}, this repository only stores and reads.
 *
 * <p>A template is one window of one doctor's recurring week: split shifts
 * are several templates for the same {@link DayOfWeek}, a weekly off day has
 * none. {@code effectiveTo} is null for an open-ended template.
 */
@Repository
public class DoctorScheduleRepository {

    public record ScheduleTemplate(UUID id, UUID clinicId, UUID doctorId, DayOfWeek dayOfWeek,
                                   String windowCode, LocalTime startTime, LocalTime endTime,
                                   int capacity, LocalDate effectiveFrom, LocalDate effectiveTo,
                                   boolean active, Instant createdAt, Instant updatedAt) {

        public ScheduleTemplate {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(clinicId, "clinicId");
            Objects.requireNonNull(doctorId, "doctorId");
            Objects.requireNonNull(dayOfWeek, "dayOfWeek");
            Objects.requireNonNull(windowCode, "windowCode");
            Objects.requireNonNull(startTime, "startTime");
            Objects.requireNonNull(endTime, "endTime");
            Objects.requireNonNull(effectiveFrom, "effectiveFrom");
        }

        /** True when this template generates a window on {@code date}. */
        public boolean appliesOn(LocalDate date) {
            Objects.requireNonNull(date, "date");
            return active
                    && dayOfWeek == date.getDayOfWeek()
                    && !date.isBefore(effectiveFrom)
                    && (effectiveTo == null || !date.isAfter(effectiveTo));
        }

        /** True when the effective ranges of two templates share at least one date. */
        public boolean effectiveRangeOverlaps(ScheduleTemplate other) {
            Objects.requireNonNull(other, "other");
            LocalDate thisTo = effectiveTo == null ? LocalDate.MAX : effectiveTo;
            LocalDate otherTo = other.effectiveTo == null ? LocalDate.MAX : other.effectiveTo;
            return !effectiveFrom.isAfter(otherTo) && !other.effectiveFrom.isAfter(thisTo);
        }

        /** True when the half-open clinic-local time ranges share more than a boundary. */
        public boolean timeOverlaps(ScheduleTemplate other) {
            Objects.requireNonNull(other, "other");
            return startTime.isBefore(other.endTime) && other.startTime.isBefore(endTime);
        }
    }

    /** A whole-clinic closure on one clinic-local date. */
    public record ClinicHoliday(UUID id, UUID clinicId, LocalDate holidayDate, String name,
                                Instant createdAt, Instant updatedAt) {
    }

    private static final String TEMPLATE_SELECT = """
            SELECT id, clinic_id, doctor_id, day_of_week, window_code, start_time, end_time,
                   capacity, effective_from, effective_to, is_active, created_at, updated_at
            FROM t_doctor_schedule
            """;

    private static final String HOLIDAY_SELECT = """
            SELECT id, clinic_id, holiday_date, name, created_at, updated_at
            FROM t_clinic_holiday
            """;

    private final JdbcClient jdbc;

    public DoctorScheduleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- schedule templates ----------

    public ScheduleTemplate insertTemplate(UUID clinicId, UUID doctorId, DayOfWeek dayOfWeek,
                                           String windowCode, LocalTime startTime, LocalTime endTime,
                                           int capacity, LocalDate effectiveFrom, LocalDate effectiveTo,
                                           boolean active) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_doctor_schedule
                            (id, clinic_id, doctor_id, day_of_week, window_code, start_time, end_time,
                             capacity, effective_from, effective_to, is_active)
                        VALUES (:id, :c, :d, :dow, :code, :start, :end, :capacity, :from, :to, :active)
                        """)
                .param("id", id)
                .param("c", clinicId)
                .param("d", doctorId)
                .param("dow", dayOfWeek.name())
                .param("code", windowCode)
                .param("start", startTime)
                .param("end", endTime)
                .param("capacity", capacity)
                .param("from", effectiveFrom)
                .param("to", effectiveTo, Types.DATE)
                .param("active", active)
                .update();
        return findTemplate(clinicId, id).orElseThrow(
                () -> new IllegalStateException("inserted schedule template " + id + " not found"));
    }

    /** Full replacement of the editable fields; clinic and doctor never move. */
    public boolean updateTemplate(ScheduleTemplate template) {
        int updated = jdbc.sql("""
                        UPDATE t_doctor_schedule
                        SET day_of_week = :dow, window_code = :code, start_time = :start,
                            end_time = :end, capacity = :capacity, effective_from = :from,
                            effective_to = :to, is_active = :active, updated_at = NOW()
                        WHERE id = :id AND clinic_id = :c AND doctor_id = :d
                        """)
                .param("dow", template.dayOfWeek().name())
                .param("code", template.windowCode())
                .param("start", template.startTime())
                .param("end", template.endTime())
                .param("capacity", template.capacity())
                .param("from", template.effectiveFrom())
                .param("to", template.effectiveTo(), Types.DATE)
                .param("active", template.active())
                .param("id", template.id())
                .param("c", template.clinicId())
                .param("d", template.doctorId())
                .update();
        return updated > 0;
    }

    public Optional<ScheduleTemplate> findTemplate(UUID clinicId, UUID templateId) {
        return jdbc.sql(TEMPLATE_SELECT + "WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId)
                .param("id", templateId)
                .query(DoctorScheduleRepository::mapTemplate)
                .optional();
    }

    /**
     * Templates of a clinic, optionally narrowed to one doctor and/or active
     * rows only, ordered so a doctor's week reads Monday-first by start time.
     * Day ordering is done in Java because the stored day names do not sort
     * in weekday order.
     */
    public List<ScheduleTemplate> listTemplates(UUID clinicId, UUID doctorId, boolean activeOnly) {
        List<ScheduleTemplate> templates = jdbc.sql(TEMPLATE_SELECT + """
                        WHERE clinic_id = :c
                          AND (:d IS NULL OR doctor_id = :d)
                          AND (:activeOnly = FALSE OR is_active = TRUE)
                        """)
                .param("c", clinicId)
                .param("d", doctorId, Types.OTHER)
                .param("activeOnly", activeOnly)
                .query(DoctorScheduleRepository::mapTemplate)
                .list();
        templates.sort(java.util.Comparator
                .comparing(ScheduleTemplate::doctorId)
                .thenComparing(t -> t.dayOfWeek().getValue())
                .thenComparing(ScheduleTemplate::startTime)
                .thenComparing(ScheduleTemplate::windowCode));
        return templates;
    }

    /** Active templates for one doctor; the generator's input for that doctor. */
    public List<ScheduleTemplate> findActiveTemplates(UUID clinicId, UUID doctorId) {
        return listTemplates(clinicId, doctorId, true);
    }

    /** Doctors of the clinic that have at least one active template. */
    public List<UUID> doctorIdsWithActiveTemplates(UUID clinicId) {
        return jdbc.sql("""
                        SELECT DISTINCT doctor_id FROM t_doctor_schedule
                        WHERE clinic_id = :c AND is_active = TRUE
                        """)
                .param("c", clinicId)
                .query(UUID.class)
                .list();
    }

    // ---------- clinic holidays ----------

    public ClinicHoliday insertHoliday(UUID clinicId, LocalDate holidayDate, String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_clinic_holiday (id, clinic_id, holiday_date, name)
                        VALUES (:id, :c, :date, :name)
                        """)
                .param("id", id)
                .param("c", clinicId)
                .param("date", holidayDate)
                .param("name", name)
                .update();
        return findHoliday(clinicId, id).orElseThrow(
                () -> new IllegalStateException("inserted clinic holiday " + id + " not found"));
    }

    public Optional<ClinicHoliday> findHoliday(UUID clinicId, UUID holidayId) {
        return jdbc.sql(HOLIDAY_SELECT + "WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId)
                .param("id", holidayId)
                .query(DoctorScheduleRepository::mapHoliday)
                .optional();
    }

    public Optional<ClinicHoliday> findHolidayOn(UUID clinicId, LocalDate holidayDate) {
        return jdbc.sql(HOLIDAY_SELECT + "WHERE clinic_id = :c AND holiday_date = :date")
                .param("c", clinicId)
                .param("date", holidayDate)
                .query(DoctorScheduleRepository::mapHoliday)
                .optional();
    }

    /** Holidays in a date range (either bound may be null), soonest first. */
    public List<ClinicHoliday> listHolidays(UUID clinicId, LocalDate from, LocalDate to) {
        return jdbc.sql(HOLIDAY_SELECT + """
                        WHERE clinic_id = :c
                          AND (:from IS NULL OR holiday_date >= :from)
                          AND (:to IS NULL OR holiday_date <= :to)
                        ORDER BY holiday_date
                        """)
                .param("c", clinicId)
                .param("from", from, Types.DATE)
                .param("to", to, Types.DATE)
                .query(DoctorScheduleRepository::mapHoliday)
                .list();
    }

    public boolean deleteHoliday(UUID clinicId, UUID holidayId) {
        int deleted = jdbc.sql("DELETE FROM t_clinic_holiday WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId)
                .param("id", holidayId)
                .update();
        return deleted > 0;
    }

    /** Holiday dates in a range, for the generator's per-date check. */
    public Set<LocalDate> holidayDates(UUID clinicId, LocalDate from, LocalDate to) {
        return listHolidays(clinicId, from, to).stream()
                .map(ClinicHoliday::holidayDate)
                .collect(Collectors.toSet());
    }

    // ---------- mappers ----------

    private static ScheduleTemplate mapTemplate(ResultSet rs, int rowNum) throws SQLException {
        return new ScheduleTemplate(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("doctor_id", UUID.class),
                DayOfWeek.valueOf(rs.getString("day_of_week")),
                rs.getString("window_code"),
                rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class),
                rs.getInt("capacity"),
                rs.getObject("effective_from", LocalDate.class),
                rs.getObject("effective_to", LocalDate.class),
                rs.getBoolean("is_active"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static ClinicHoliday mapHoliday(ResultSet rs, int rowNum) throws SQLException {
        return new ClinicHoliday(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getObject("holiday_date", LocalDate.class),
                rs.getString("name"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
