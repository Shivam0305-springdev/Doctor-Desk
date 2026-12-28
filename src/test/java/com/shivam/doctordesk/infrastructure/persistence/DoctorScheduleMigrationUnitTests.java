package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V11 (issue #32) against drift from the Java model: every
 * {@link DayOfWeek} must be allowed by the day check constraint, and the
 * template/holiday/provenance schema the generator relies on must exist.
 */
class DoctorScheduleMigrationUnitTests {


    // Issue #59: CREATE TABLE statements live in the V1 baseline; the
    // ALTERs stayed in this version's script. Guard both together.
    private static String baselineSql() throws IOException {
        try (InputStream in = DoctorScheduleMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String migrationSql() throws IOException {
        try (InputStream in = DoctorScheduleMigrationUnitTests.class
                .getResourceAsStream(
                        "/db/migration/V11__doctor_schedule_templates_and_clinic_holidays.sql")) {
            assertThat(in).as("V11 migration on classpath").isNotNull();
            return baselineSql() + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void createsDoctorScheduleTableWithReferencesAndChecks() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_doctor_schedule");
        assertThat(sql).contains("clinic_id      UUID        NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains("doctor_id      UUID        NOT NULL REFERENCES t_doctor_master (id)");
        assertThat(sql).contains("window_code    VARCHAR(30) NOT NULL");
        assertThat(sql).contains("capacity       INT         NOT NULL DEFAULT 4");
        assertThat(sql).contains("effective_from DATE        NOT NULL");
        assertThat(sql).contains("effective_to   DATE");
        assertThat(sql).contains("is_active      BOOLEAN     NOT NULL DEFAULT TRUE");
        assertThat(sql).contains("chk_doctor_schedule_time_range CHECK (start_time < end_time)");
        assertThat(sql).contains("chk_doctor_schedule_capacity CHECK (capacity > 0)");
        assertThat(sql).contains("chk_doctor_schedule_effective_range");
        assertThat(sql).contains("idx_doctor_schedule_lookup");
    }

    @Test
    void dayOfWeekConstraintMatchesJavaEnum() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("chk_doctor_schedule_day");
        for (DayOfWeek day : DayOfWeek.values()) {
            assertThat(sql).contains("'" + day.name() + "'");
        }
    }

    @Test
    void createsClinicHolidayTableUniquePerClinicDate() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_clinic_holiday");
        assertThat(sql).contains("holiday_date DATE         NOT NULL");
        assertThat(sql).contains("CONSTRAINT uq_clinic_holiday UNIQUE (clinic_id, holiday_date)");
        assertThat(sql).contains("idx_clinic_holiday_lookup");
    }

    @Test
    void linksGeneratedWindowsToTheirTemplate() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ALTER TABLE t_slot_windows");
        assertThat(sql).contains(
                "ADD COLUMN schedule_template_id UUID REFERENCES t_doctor_schedule (id)");
        assertThat(sql).contains("idx_slot_schedule_template");
    }
}
