-- Issue #59: the CREATE TABLE statement(s) from this script moved verbatim
-- into the V1__init_schema.sql baseline; only the ALTERs remain here.
-- Issue #25: real-time receptionist notification on human handoff.
--
-- Until now HandoffNotifier only logged, so a patient routed to
-- HUMAN_HANDOFF waited in silence. This migration adds:
--
--   * t_clinic_notification_contacts — the clinic staff WhatsApp number(s)
--     that receive handoff alerts (config per clinic, managed through the
--     admin API; no secrets here, env-only secrets are unchanged).
--   * t_clinic_master.handoff_escalation_minutes — per-clinic re-notify
--     delay when staff have not acknowledged an episode (pilot default 15).
--   * t_handoff_episodes — one row per handoff episode (entry into
--     HUMAN_HANDOFF, or an emergency-keyword alert). The partial unique
--     index admits at most one OPEN episode per clinic + patient phone, so
--     repeat patient messages during handoff can never create a second
--     episode (and therefore never re-notify staff). An episode closes when
--     the patient leaves HUMAN_HANDOFF (menu / cancel / reschedule /
--     12-hour timeout); acknowledgement stops escalation but keeps the
--     episode visible until it closes.
--   * t_handoff_notifications — one row per staff notification attempt
--     series (initial alert + each escalation, per staff contact), with
--     attempts, delivery status and the last error, reusing the
--     t_notification_outbox / t_outbound_messages idempotency pattern:
--     idempotency_key is 'handoff:<episodeId>:<kind>:<escalationNumber>:
--     <staffContactId>' and is unique, and the same key is passed to
--     t_outbound_messages, so retried dispatch cannot message staff twice.
--     A clinic with no active staff contact gets a terminally FAILED row
--     (recipient_phone NULL, error NO_STAFF_CONTACT) instead of silence, so
--     the misconfiguration is visible on the admin handoff list.
--
-- Patient name/phone and the last-message summary are snapshotted on the
-- episode because the staff message needs them even if the patient row
-- changes later; they are sent in full only to the configured staff
-- number(s) and are masked in application logs (Phone.mask).
--
-- Rollback (manual, as with V5-V11):
--   ALTER TABLE t_clinic_master DROP COLUMN handoff_escalation_minutes;

ALTER TABLE t_clinic_master
    ADD COLUMN handoff_escalation_minutes INT NOT NULL DEFAULT 15;
ALTER TABLE t_clinic_master
    ADD CONSTRAINT chk_clinic_handoff_escalation_minutes
        CHECK (handoff_escalation_minutes BETWEEN 1 AND 1440);

