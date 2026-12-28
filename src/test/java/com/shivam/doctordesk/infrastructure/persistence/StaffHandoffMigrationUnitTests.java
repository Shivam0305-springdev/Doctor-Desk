package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the staff-action DDL (issue #26, now in the V1 baseline per #59) against drift from the Java staff
 * handoff model: the audit table with actor, idempotency uniqueness,
 * outbound link, action/status check constraints, and the queue/window
 * indexes must stay in the DDL.
 */
class StaffHandoffMigrationUnitTests {

    private static String migrationSql() throws IOException {
        try (InputStream in = StaffHandoffMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void staffActionsAreAuditedWithActorAndIdempotency() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_handoff_staff_actions");
        assertThat(sql).contains("clinic_id               UUID         NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains("session_id              UUID         NOT NULL REFERENCES t_chat_sessions (id)");
        assertThat(sql).contains("episode_id              UUID REFERENCES t_handoff_episodes (id)");
        assertThat(sql).contains("actor                   VARCHAR(150) NOT NULL");
        assertThat(sql).contains("CONSTRAINT uq_handoff_staff_action_idempotency");
        assertThat(sql).contains("UNIQUE (clinic_id, session_id, action, idempotency_key)");
        assertThat(sql).contains("outbound_message_id     UUID REFERENCES t_outbound_messages (id)");
        assertThat(sql).contains("seq                     BIGINT GENERATED ALWAYS AS IDENTITY");
        for (StaffActionKind kind : StaffActionKind.values()) {
            assertThat(sql).contains("'" + kind.name() + "'");
        }
        for (StaffActionStatus status : StaffActionStatus.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
    }

    @Test
    void queueAndWindowLookupsAreIndexed() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE INDEX idx_handoff_staff_action_session");
        assertThat(sql).contains("CREATE INDEX idx_handoff_staff_action_episode");
        assertThat(sql).contains("CREATE INDEX idx_chat_sessions_handoff_queue");
        assertThat(sql).contains("WHERE state = 'HUMAN_HANDOFF'");
        assertThat(sql).contains("CREATE INDEX idx_inbound_clinic_phone_received");
        // The derived outbound idempotency keys the service builds.
        assertThat(sql).contains("'staff-reply:<sessionId>:<key>'");
        assertThat(sql).contains("'return-to-bot:<sessionId>:<key>'");
    }
}
