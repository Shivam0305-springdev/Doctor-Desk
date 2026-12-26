package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Status;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards migration V7 (issue #16) against drift from the Java outbox model:
 * the idempotency-key uniqueness, status check constraint and dispatch /
 * follow-up indexes the queue relies on must stay in the DDL.
 */
class NotificationOutboxMigrationUnitTests {

    private static String migrationSql() throws IOException {
        try (InputStream in = NotificationOutboxMigrationUnitTests.class
                .getResourceAsStream("/db/migration/V7__notification_outbox.sql")) {
            assertThat(in).as("V7 migration on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void createsOutboxWithReferencesAndSnapshot() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("CREATE TABLE t_notification_outbox");
        assertThat(sql).contains("clinic_id         UUID        NOT NULL REFERENCES t_clinic_master (id)");
        assertThat(sql).contains(
                "unavailability_id UUID        NOT NULL REFERENCES t_doctor_unavailability (id)");
        assertThat(sql).contains(
                "appointment_id    UUID        NOT NULL REFERENCES t_appointment_master (id)");
        assertThat(sql).contains("recipient_phone   VARCHAR(20) NOT NULL");
        assertThat(sql).contains("doctor_name       VARCHAR(150) NOT NULL");
        assertThat(sql).contains("appointment_date  DATE        NOT NULL");
        assertThat(sql).contains("created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()");
        assertThat(sql).contains("updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()");
    }

    @Test
    void idempotencyKeyIsUniquePerNotice() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("idempotency_key   VARCHAR(160) NOT NULL");
        assertThat(sql).contains("CONSTRAINT uq_notification_outbox_key UNIQUE (idempotency_key)");
        assertThat(sql).contains(
                "CONSTRAINT uq_notification_outbox_appointment UNIQUE (unavailability_id, appointment_id)");
        // The key format the enqueue path builds.
        assertThat(sql).contains("unavail:<unavailabilityId>:<appointmentId>");
    }

    @Test
    void statusConstraintMatchesJavaEnumAndOutcomesArePersisted() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("chk_notification_outbox_status");
        for (Status status : Status.values()) {
            assertThat(sql).contains("'" + status.name() + "'");
        }
        assertThat(sql).contains("attempts          INT         NOT NULL DEFAULT 0");
        assertThat(sql).contains("next_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()");
        assertThat(sql).contains("claimed_at        TIMESTAMPTZ");
        assertThat(sql).contains("sent_at           TIMESTAMPTZ");
        assertThat(sql).contains("last_error_code   VARCHAR(50)");
        assertThat(sql).contains("last_error_message TEXT");
    }

    @Test
    void indexesCoverDispatchClaimAndManualFollowUp() throws IOException {
        String sql = migrationSql();

        assertThat(sql).contains("idx_notification_outbox_due");
        assertThat(sql).contains("ON t_notification_outbox (status, next_attempt_at, created_at)");
        assertThat(sql).contains("idx_notification_outbox_clinic_status");
        assertThat(sql).contains("idx_notification_outbox_unavailability");
    }
}
