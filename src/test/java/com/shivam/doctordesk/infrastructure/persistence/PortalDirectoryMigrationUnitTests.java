package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V19 (issue #38) against drift: patient notes/opt-out
 * provenance, clinic profile columns with the monotonic profile version,
 * and the DPDP directory audit trail.
 */
class PortalDirectoryMigrationUnitTests {


    // Issue #59: CREATE TABLE statements live in the V1 baseline; the
    // ALTERs stayed in this version's script. Guard both together.
    private static String baselineSql() throws IOException {
        try (InputStream in = PortalDirectoryMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String migrationSql() throws IOException {
        try (InputStream in = PortalDirectoryMigrationUnitTests.class
                .getResourceAsStream(
                        "/db/migration/V19__portal_patient_directory_and_clinic_profile.sql")) {
            assertThat(in).as("V19 migration on classpath").isNotNull();
            return baselineSql() + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void addsPatientNotesAndOptOutProvenance() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ALTER TABLE t_patient_master ADD COLUMN notes TEXT");
        assertThat(sql).contains("ADD COLUMN opted_out_at TIMESTAMPTZ");
        assertThat(sql).contains("ADD COLUMN opt_out_source VARCHAR(20)");
        assertThat(sql).contains("chk_patient_opt_out_source");
        assertThat(sql).contains("opt_out_source IN ('STOP', 'PORTAL')");
        assertThat(sql).contains("idx_patient_clinic_name");
    }

    @Test
    void addsClinicProfileWithVersioning() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ADD COLUMN address VARCHAR(500)");
        assertThat(sql).contains("ADD COLUMN city VARCHAR(100)");
        assertThat(sql).contains("ADD COLUMN contact_phone VARCHAR(20)");
        assertThat(sql).contains("ADD COLUMN contact_email VARCHAR(254)");
        assertThat(sql).contains("ADD COLUMN consultation_fee_paise BIGINT");
        assertThat(sql).contains("chk_clinic_consultation_fee");
        assertThat(sql).contains("ADD COLUMN services_json TEXT NOT NULL DEFAULT '[]'");
        assertThat(sql).contains("ADD COLUMN faq_json TEXT NOT NULL DEFAULT '[]'");
        assertThat(sql).contains("ADD COLUMN profile_version BIGINT NOT NULL DEFAULT 1");
        assertThat(sql).contains("ADD COLUMN profile_updated_at TIMESTAMPTZ");
    }

    @Test
    void createsDirectoryAuditTrail() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_portal_directory_audit_event");
        assertThat(sql).contains("actor_user_id UUID REFERENCES t_clinic_user (id)");
        assertThat(sql).contains("chk_directory_audit_event");
        assertThat(sql).contains("'PATIENT_UPDATED', 'PATIENT_MERGED', "
                + "'PATIENT_OPT_OUT_CHANGED'");
        assertThat(sql).contains("'EXPORT_PATIENTS', 'EXPORT_APPOINTMENTS'");
        assertThat(sql).contains("idx_directory_audit_clinic");
        assertThat(sql).contains("idx_directory_audit_entity");
    }
}
