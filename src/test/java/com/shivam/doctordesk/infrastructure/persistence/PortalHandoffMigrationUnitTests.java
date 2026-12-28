package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the read-marker DDL (issue #37, now in the V1 baseline per
 * #59) against drift: per-user read markers keyed by (episode, user)
 * with clinic/user/episode references, and the outbound-by-patient
 * history index. The inbox reuses episodes (#25) and staff actions
 * (#26); there is no second handoff model.
 */
class PortalHandoffMigrationUnitTests {

    private static String migrationSql() throws IOException {
        try (InputStream in = PortalHandoffMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void createsPerUserReadMarkers() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_handoff_read_markers");
        assertThat(sql).contains("episode_id   UUID        NOT NULL REFERENCES t_handoff_episodes (id)");
        assertThat(sql).contains("clinic_id    UUID        NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains("user_id      UUID        NOT NULL REFERENCES t_clinic_user (id)");
        assertThat(sql).contains("last_read_at TIMESTAMPTZ NOT NULL");
        assertThat(sql).contains(
                "CONSTRAINT pk_handoff_read_marker PRIMARY KEY (episode_id, user_id)");
        assertThat(sql).contains("idx_handoff_read_marker_user");
    }

    @Test
    void indexesOutboundHistoryByPatient() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE INDEX idx_outbound_clinic_phone_created");
        assertThat(sql).contains("ON t_outbound_messages (clinic_id, to_phone, created_at DESC)");
    }
}
