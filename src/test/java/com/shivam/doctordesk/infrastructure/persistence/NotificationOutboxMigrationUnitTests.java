package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Status;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the outbox DDL (issue #16, now in the V1 baseline per #59) and V8 (issue #18) against drift from
 * the Java outbox model: the idempotency-key uniqueness, notice-kind and
 * status check constraints and dispatch / reminder / follow-up indexes
 * the queue relies on must stay in the DDL.
 */
class NotificationOutboxMigrationUnitTests {

    private static String migrationSql() throws IOException {
        return migrationSql("/db/migration/V1__init_schema.sql"); // was V7, consolidated in #59
    }

    private static String migrationSql(String path) throws IOException {
        try (InputStream in = NotificationOutboxMigrationUnitTests.class
                .getResourceAsStream(path)) {
            assertThat(in).as(path + " on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String reminderMigrationSql() throws IOException {
        return migrationSql("/db/migration/V8__notification_reminder_and_follow_up.sql");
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
        String reminderSql = reminderMigrationSql();

        assertThat(sql).contains("chk_notification_outbox_status");
        for (Status status : Status.values()) {
            // SKIPPED arrives with V8; the rest are in V7.
            assertThat(sql + reminderSql).contains("'" + status.name() + "'");
        }
        assertThat(reminderSql).contains(
                "CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED', 'SKIPPED'))");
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

    @Test
    void reminderKindAllowsExactlyOneReminderPerAppointment() throws IOException {
        String sql = reminderMigrationSql();

        assertThat(sql).contains(
                "ADD COLUMN notice_kind VARCHAR(20) NOT NULL DEFAULT 'INITIAL'");
        assertThat(sql).contains("chk_notification_outbox_kind");
        for (Kind kind : Kind.values()) {
            assertThat(sql).contains("'" + kind.name() + "'");
        }
        // V7's one-notice constraint is replaced by one-per-kind, so the
        // reminder can coexist with the initial notice exactly once.
        assertThat(sql).contains("DROP CONSTRAINT uq_notification_outbox_appointment");
        assertThat(sql).contains("CONSTRAINT uq_notification_outbox_appointment_kind");
        assertThat(sql).contains("UNIQUE (unavailability_id, appointment_id, notice_kind)");
        // The reminder key format the enqueue path builds.
        assertThat(sql).contains("unavail-reminder:<unavailabilityId>:<appointmentId>");
    }

    @Test
    void reminderAndFollowUpIndexesExist() throws IOException {
        String sql = reminderMigrationSql();

        assertThat(sql).contains("idx_notification_outbox_reminder_due");
        assertThat(sql).contains("ON t_notification_outbox (notice_kind, status, sent_at)");
        assertThat(sql).contains("idx_notification_outbox_follow_up");
        assertThat(sql).contains(
                "ON t_notification_outbox (clinic_id, notice_kind, status, appointment_date)");
    }
}
