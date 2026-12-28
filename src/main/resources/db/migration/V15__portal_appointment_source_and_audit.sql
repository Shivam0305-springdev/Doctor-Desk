-- Issue #59: the CREATE TABLE statement(s) from this script moved verbatim
-- into the V1__init_schema.sql baseline; only the ALTERs remain here.
-- Issue #34: clinic-portal appointment management for reception.
--
--   * t_appointment_master.source — where the booking came from:
--     WHATSAPP (patient booked in chat), WALK_IN (reception added a
--     patient at the desk) or PORTAL (staff booked ahead from the
--     portal, e.g. a phone-in). Every appointment that exists before
--     this migration was created through WhatsApp — it was the only
--     booking channel — so the backfill is WHATSAPP for all of them.
--     The column default stays WHATSAPP so any insert that does not
--     name a source (the WhatsApp booking path) is recorded correctly;
--     the portal always writes its source explicitly.
--   * t_appointment_audit_event — who did what to an appointment from
--     the portal, and when: creation (walk-in/portal), every staff
--     status change, and portal reschedules. Rows carry ids, actor and
--     status names only — never patient names or phone numbers —
--     matching the unavailability/auth audit practice (V9/V14). Events
--     are written in the same transaction as the action they record.
--
-- Rollback (manual, as with V5-V14):
--   DROP INDEX idx_appt_portal_list;
--   ALTER TABLE t_appointment_master DROP CONSTRAINT chk_appointment_source;
--   ALTER TABLE t_appointment_master DROP COLUMN source;

-- 1. Booking source, backfilled from the only pre-portal channel.
ALTER TABLE t_appointment_master ADD COLUMN source VARCHAR(20);

UPDATE t_appointment_master SET source = 'WHATSAPP' WHERE source IS NULL;

ALTER TABLE t_appointment_master
    ALTER COLUMN source SET NOT NULL,
    ALTER COLUMN source SET DEFAULT 'WHATSAPP',
    ADD CONSTRAINT chk_appointment_source
        CHECK (source IN ('WHATSAPP', 'WALK_IN', 'PORTAL'));

-- Portal day list: one clinic, optionally one doctor/status, ordered by
-- window; the window join supplies the date.
CREATE INDEX idx_appt_portal_list
    ON t_appointment_master (clinic_id, doctor_id, status);


