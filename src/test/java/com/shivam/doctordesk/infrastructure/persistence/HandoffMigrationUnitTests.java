package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V12 (issue #25) against drift from the Java handoff
 * model: staff contacts, the per-clinic escalation delay, the
 * one-open-episode partial unique index, notification idempotency, and
 * the reason/status/kind check constraints must stay in the DDL.
 */
class HandoffMigrationUnitTests {


    // Issue #59: CREATE TABLE statements live in the V1 baseline; the
    // ALTERs stayed in this version's script. Guard both together.
    private static String baselineSql() throws IOException {
        try (InputStream in = HandoffMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V1__init_schema.sql")) {
            assertThat(in).as("V1 baseline on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String migrationSql() throws IOException {
        try (InputStream in = HandoffMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V12__handoff_episodes_and_staff_notification.sql")) {
            assertThat(in).as("V12 migration on classpath").isNotNull();
            return baselineSql() + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void staffContactsAndEscalationDelayArePerClinicConfig() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_clinic_notification_contacts");
        assertThat(sql).contains("clinic_id  UUID         NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains("phone_e164 VARCHAR(20)  NOT NULL");
        assertThat(sql).contains("CONSTRAINT uq_clinic_notification_contact UNIQUE (clinic_id, phone_e164)");
        assertThat(sql).contains("ADD COLUMN handoff_escalation_minutes INT NOT NULL DEFAULT 15");
        assertThat(sql).contains("chk_clinic_handoff_escalation_minutes");
    }

    @Test
    void exactlyOneOpenEpisodePerPatientIsEnforced() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_handoff_episodes");
        assertThat(sql).contains("CREATE UNIQUE INDEX uq_handoff_episode_open");
        assertThat(sql).contains("ON t_handoff_episodes (clinic_id, patient_phone)");
        assertThat(sql).contains("WHERE status = 'OPEN'");
        assertThat(sql).contains("idx_handoff_episode_escalation");
        assertThat(sql).contains("ON t_handoff_episodes (status, next_escalation_at)");
        for (Reason reason : Reason.values()) {
            assertThat(sql).contains("'" + reason.name() + "'");
        }
        for (EpisodeStatus status : EpisodeStatus.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
    }

    @Test
    void notificationsPersistAttemptsStatusAndIdempotency() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_handoff_notifications");
        assertThat(sql).contains("episode_id        UUID        NOT NULL REFERENCES t_handoff_episodes (id)");
        assertThat(sql).contains("idempotency_key   VARCHAR(160) NOT NULL");
        assertThat(sql).contains("CONSTRAINT uq_handoff_notification_key UNIQUE (idempotency_key)");
        assertThat(sql).contains("UNIQUE (episode_id, staff_contact_id, kind, escalation_number)");
        // The key format the enqueue path builds.
        assertThat(sql).contains("handoff:<episodeId>:<kind>:<escalationNumber>:");
        assertThat(sql).contains("attempts          INT         NOT NULL DEFAULT 0");
        assertThat(sql).contains("next_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()");
        assertThat(sql).contains("last_error_code   VARCHAR(50)");
        assertThat(sql).contains("idx_handoff_notification_due");
        assertThat(sql).contains("idx_handoff_notification_clinic_status");
        for (NotificationKind kind : NotificationKind.values()) {
            assertThat(sql).contains("'" + kind.name() + "'");
        }
        for (NotificationStatus status : NotificationStatus.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
    }
}
