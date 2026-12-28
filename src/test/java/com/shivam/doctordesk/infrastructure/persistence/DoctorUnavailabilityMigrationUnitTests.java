package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.booking.SlotWindowStatus;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.EventType;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V5 (issue #19) against drift from the Java status models:
 * every enum value must be allowed by the matching database check constraint.
 */
class DoctorUnavailabilityMigrationUnitTests {


    // Issue #59: CREATE TABLE statements live in the V1 baseline; the
    // ALTERs stayed in this version's script. Guard both together.
    private static String baselineSql() throws IOException {
        try (InputStream in = DoctorUnavailabilityMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String migrationSql() throws IOException {
        try (InputStream in = DoctorUnavailabilityMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V5__doctor_unavailability_and_appointment_status.sql")) {
            assertThat(in).as("V5 migration on classpath").isNotNull();
            return baselineSql() + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void createsDoctorUnavailabilityTableWithReferencesAndTimestamps() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_doctor_unavailability");
        assertThat(sql).contains("clinic_id        UUID        NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains("doctor_id        UUID        NOT NULL REFERENCES t_doctor_master (id)");
        assertThat(sql).contains("unavailable_date DATE        NOT NULL");
        assertThat(sql).contains("reason_internal  TEXT");
        assertThat(sql).contains("created_by       VARCHAR(100)");
        assertThat(sql).contains("created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()");
        assertThat(sql).contains("updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()");
    }

    @Test
    void fullDayIsNullRangeAndPartialRangesAreValidated() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("chk_unavailability_time_range");
        assertThat(sql).contains("(from_time IS NULL AND to_time IS NULL)");
        assertThat(sql).contains("from_time < to_time");
    }

    @Test
    void kindAndStatusConstraintsMatchJavaEnums() throws IOException {
        String sql = migrationSql();

        for (Kind kind : Kind.values()) {
            assertThat(sql).contains("'" + kind.name() + "'");
        }
        // CONFIRMED arrived in V6 (issue #14); every other status is in V5.
        for (Status status : Status.values()) {
            if (status != Status.CONFIRMED) {
                assertThat(sql).contains("'" + status.name() + "'");
            }
        }
        assertThat(sql).contains("chk_unavailability_kind");
        assertThat(sql).contains("chk_unavailability_status");
        assertThat(sql).contains("idx_doctor_unavailability_doctor_date");
    }

    @Test
    void v6AddsConfirmedStatusForStaffConfirmation() throws IOException {
        String sql;
        try (InputStream in = DoctorUnavailabilityMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V6__unavailability_confirmed_status.sql")) {
            assertThat(in).as("V6 migration on classpath").isNotNull();
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(sql).contains("ALTER TABLE t_doctor_unavailability");
        assertThat(sql).contains("DROP CONSTRAINT chk_unavailability_status");
        for (Status status : Status.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
    }

    @Test
    void slotWindowsGainAvailabilityAndStatusWithBackfill() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ALTER TABLE t_slot_windows");
        assertThat(sql).contains("ADD COLUMN is_available BOOLEAN     NOT NULL DEFAULT TRUE");
        assertThat(sql).contains("ADD COLUMN status       VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE'");
        assertThat(sql).contains("SET is_available = is_active");
        assertThat(sql).contains("chk_slot_window_status");
        assertThat(sql).contains("chk_slot_window_availability");
        assertThat(sql).contains("idx_slot_available_lookup");
        for (SlotWindowStatus status : SlotWindowStatus.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
    }

    @Test
    void appointmentStatusConstraintIncludesRescheduleRequiredAndAllExistingStatuses() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ALTER TABLE t_appointment_master");
        assertThat(sql).contains("chk_appointment_status");
        for (AppointmentStatus status : AppointmentStatus.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
        assertThat(sql).contains("idx_appt_reschedule_required");
    }

    @Test
    void v17AddsRevokedAuditEventForPortalRevoke() throws IOException {
        String sql;
        try (InputStream in = DoctorUnavailabilityMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V17__unavailability_revoked_audit_event.sql")) {
            assertThat(in).as("V17 migration on classpath").isNotNull();
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(sql).contains("ALTER TABLE t_unavailability_audit_event");
        assertThat(sql).contains("DROP CONSTRAINT chk_unavailability_audit_event_type");
        for (EventType eventType : EventType.values()) {
            assertThat(sql).contains("'" + eventType.name() + "'");
        }
    }
}
