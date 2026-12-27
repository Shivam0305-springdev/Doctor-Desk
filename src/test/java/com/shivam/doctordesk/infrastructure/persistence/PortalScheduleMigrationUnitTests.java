package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V16 (issue #35) against drift: the manual-override
 * flag generation respects, and positivity checks on the consult/slot
 * lengths that now drive capacity derivation.
 */
class PortalScheduleMigrationUnitTests {

    private static String migrationSql() throws IOException {
        try (InputStream in = PortalScheduleMigrationUnitTests.class
                .getResourceAsStream(
                        "/db/migration/V16__portal_slot_manual_override.sql")) {
            assertThat(in).as("V16 migration on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void addsManualOverrideDefaultingFalse() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("ALTER TABLE t_slot_windows");
        assertThat(sql).contains("ADD COLUMN manual_override BOOLEAN NOT NULL DEFAULT FALSE");
    }

    @Test
    void consultAndSlotLengthsBecomePositive() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("chk_doctor_consult_mins CHECK (consult_mins > 0)");
        assertThat(sql).contains(
                "chk_clinic_slot_duration_mins CHECK (slot_duration_mins > 0)");
    }
}
