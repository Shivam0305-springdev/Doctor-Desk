Database setup

The schema is managed by Flyway migrations in
src/main/resources/db/migration.

Current migrations:
- V1__incoming_payload_log.sql
- V2__baseline_clinic_tables.sql
- V3__outbound_message_trace.sql
- V4__seed_pilot_test_data.sql

Local seed data is pilot-only and should not contain real production
patient data. Replace the placeholder WhatsApp Phone Number ID before
running a clinic integration test.
