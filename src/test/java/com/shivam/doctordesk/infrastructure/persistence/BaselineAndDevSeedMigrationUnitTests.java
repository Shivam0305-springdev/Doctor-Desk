package com.shivam.doctordesk.infrastructure.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards issue #59: every CREATE TABLE / CREATE SEQUENCE lives in the
 * single V1 baseline, the remaining versioned scripts are ALTER-only,
 * no seed data runs outside the dev profile, and the dev seed stays
 * rich, deterministic and idempotent.
 */
class BaselineAndDevSeedMigrationUnitTests {

    private static final List<String> EXPECTED_TABLES = List.of(
            "t_incoming_payload_log", "t_clinic_master", "t_doctor_master",
            "t_patient_master", "t_slot_windows", "t_appointment_master",
            "t_chat_sessions", "t_inbound_messages", "t_outbound_messages",
            "t_doctor_unavailability", "t_notification_outbox",
            "t_unavailability_audit_event", "t_doctor_schedule",
            "t_clinic_holiday", "t_clinic_notification_contacts",
            "t_handoff_episodes", "t_handoff_notifications",
            "t_handoff_staff_actions", "t_clinic_user",
            "t_clinic_refresh_token", "t_clinic_password_reset_token",
            "t_clinic_auth_audit", "t_appointment_audit_event",
            "t_handoff_read_markers", "t_portal_directory_audit_event");

    private static String resource(String path) throws IOException {
        try (InputStream in = BaselineAndDevSeedMigrationUnitTests.class
                .getResourceAsStream(path)) {
            assertThat(in).as(path + " on classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String stripComments(String sql) {
        return sql.lines()
                .filter(line -> !line.stripLeading().startsWith("--"))
                .reduce("", (a, b) -> a + b + "\n");
    }

    @Test
    void baselineHoldsEveryCreateTableAndSequence() throws IOException {
        String sql = resource("/db/migration/V1__init_schema.sql");

        for (String table : EXPECTED_TABLES) {
            assertThat(sql).contains("CREATE TABLE " + table);
        }
        assertThat(sql).contains("CREATE SEQUENCE incoming_payload_log_seq");
        // Schema only: the baseline must never seed rows.
        assertThat(sql).doesNotContain("INSERT INTO");
    }

    @Test
    void remainingVersionedScriptsAreAlterOnlyAndSeedFree() throws IOException {
        Path dir = Path.of("src/main/resources/db/migration");
        List<String> names;
        try (Stream<Path> files = Files.list(dir)) {
            names = files.map(p -> p.getFileName().toString()).sorted().toList();
        }

        assertThat(names).containsExactly(
                "V10__patient_name_source.sql",
                "V11__doctor_schedule_templates_and_clinic_holidays.sql",
                "V12__handoff_episodes_and_staff_notification.sql",
                "V15__portal_appointment_source_and_audit.sql",
                "V16__portal_slot_manual_override.sql",
                "V17__unavailability_revoked_audit_event.sql",
                "V19__portal_patient_directory_and_clinic_profile.sql",
                "V1__init_schema.sql",
                "V5__doctor_unavailability_and_appointment_status.sql",
                "V6__unavailability_confirmed_status.sql",
                "V8__notification_reminder_and_follow_up.sql",
                "V9__unavailability_audit.sql");

        for (String name : names) {
            if (name.equals("V1__init_schema.sql")) {
                continue;
            }
            String sql = stripComments(Files.readString(dir.resolve(name)));
            assertThat(sql).as(name + " is ALTER-only")
                    .doesNotContain("CREATE TABLE")
                    .doesNotContain("CREATE SEQUENCE")
                    .doesNotContain("INSERT INTO");
        }
    }

    @Test
    void devSeedIsRichDeterministicAndIdempotent() throws IOException {
        String sql = stripComments(
                resource("/db/migration-dev/R__dev_seed_rich_context.sql"));

        // Rich context: patients, appointments, windows, handoffs, outbox.
        assertThat(sql).contains("generate_series(1, 84)");
        assertThat(sql).contains("generate_series(1, 165)");
        assertThat(sql).contains("generate_series(-14, 30)");
        for (String status : List.of("CONFIRMED", "BOOKED_EXPECTED", "CANCELLED",
                "COMPLETED", "NO_SHOW", "RESCHEDULE_REQUIRED", "OVERFLOW_REVIEW")) {
            assertThat(sql).contains("'" + status + "'");
        }
        assertThat(sql).contains("t_handoff_episodes")
                .contains("t_notification_outbox")
                .contains("t_clinic_user")
                .contains("CURRENT_DATE");

        // Deterministic and safe to re-run: no random(), conflict-safe.
        assertThat(sql).doesNotContain("random()");
        long inserts = sql.lines().filter(l -> l.startsWith("INSERT INTO")).count();
        long conflicts = sql.lines().filter(l -> l.contains("ON CONFLICT DO NOTHING")).count();
        assertThat(conflicts).isGreaterThanOrEqualTo(inserts);
    }

    @Test
    void seedLocationIsDevProfileOnly() throws IOException {
        String dev = Files.readString(
                Path.of("src/main/resources/application-dev.yaml"));
        String main = Files.readString(
                Path.of("src/main/resources/application.yaml"));

        assertThat(dev).contains("classpath:db/migration-dev");
        assertThat(main).doesNotContain("migration-dev");
    }
}
