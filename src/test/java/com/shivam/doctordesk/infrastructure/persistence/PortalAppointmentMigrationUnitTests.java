package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V15 (issue #34) against drift from the Java model:
 * every {@link AppointmentSource} and {@link AppointmentStatus} must be
 * allowed by the check constraints, existing appointments must backfill
 * to WHATSAPP (the only pre-portal channel), and the staff audit table
 * must carry actor/event/status with clinic + appointment references.
 */
class PortalAppointmentMigrationUnitTests {


    // Issue #59: CREATE TABLE statements live in the V1 baseline; the
    // ALTERs stayed in this version's script. Guard both together.
    private static String baselineSql() throws IOException {
        try (InputStream in = PortalAppointmentMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String migrationSql() throws IOException {
        try (InputStream in = PortalAppointmentMigrationUnitTests.class
                .getResourceAsStream(
                        "/db/migration/V15__portal_appointment_source_and_audit.sql")) {
            assertThat(in).as("V15 migration on classpath").isNotNull();
            return baselineSql() + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void addsSourceColumnBackfilledToWhatsapp() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ALTER TABLE t_appointment_master ADD COLUMN source VARCHAR(20)");
        assertThat(sql).contains("UPDATE t_appointment_master SET source = 'WHATSAPP'");
        assertThat(sql).contains("ALTER COLUMN source SET NOT NULL");
        assertThat(sql).contains("ALTER COLUMN source SET DEFAULT 'WHATSAPP'");
        assertThat(sql).contains("chk_appointment_source");
        for (AppointmentSource source : AppointmentSource.values()) {
            assertThat(sql).contains("'" + source.name() + "'");
        }
        assertThat(sql).contains("idx_appt_portal_list");
    }

    @Test
    void createsStaffAuditTableWithActorEventAndStatuses() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_appointment_audit_event");
        assertThat(sql).contains("clinic_id      UUID        NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains(
                "appointment_id UUID        NOT NULL REFERENCES t_appointment_master (id)");
        assertThat(sql).contains("actor_user_id  UUID        NOT NULL REFERENCES t_clinic_user (id)");
        assertThat(sql).contains("actor_role     VARCHAR(20) NOT NULL");
        assertThat(sql).contains("event_type     VARCHAR(30) NOT NULL");
        assertThat(sql).contains("'CREATED', 'STATUS_CHANGED', 'RESCHEDULED'");
        assertThat(sql).contains("chk_appt_audit_event");
        assertThat(sql).contains("chk_appt_audit_role");
        assertThat(sql).contains("chk_appt_audit_from_status");
        assertThat(sql).contains("chk_appt_audit_to_status");
        for (AppointmentStatus status : AppointmentStatus.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
        assertThat(sql).contains("idx_appt_audit_appointment");
        assertThat(sql).contains("idx_appt_audit_clinic");
    }
}
