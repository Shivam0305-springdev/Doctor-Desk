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
--   DROP TABLE t_appointment_audit_event;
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

-- 2. Staff-action audit trail for portal appointment management.
CREATE TABLE t_appointment_audit_event
(
    id             UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    seq            BIGINT GENERATED ALWAYS AS IDENTITY, -- stable trail order
    clinic_id      UUID        NOT NULL REFERENCES t_clinic_master (id),
    appointment_id UUID        NOT NULL REFERENCES t_appointment_master (id),
    actor_user_id  UUID        NOT NULL REFERENCES t_clinic_user (id),
    actor_name     VARCHAR(150), -- display name at action time
    actor_role     VARCHAR(20) NOT NULL, -- ADMIN | RECEPTION | DOCTOR
    event_type     VARCHAR(30) NOT NULL,
    -- CREATED | STATUS_CHANGED | RESCHEDULED
    from_status    VARCHAR(30), -- NULL for CREATED
    to_status      VARCHAR(30),
    detail         VARCHAR(300), -- ids / source only, never PII
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_appt_audit_event CHECK (event_type IN (
        'CREATED', 'STATUS_CHANGED', 'RESCHEDULED')),
    CONSTRAINT chk_appt_audit_role CHECK (actor_role IN (
        'ADMIN', 'RECEPTION', 'DOCTOR')),
    CONSTRAINT chk_appt_audit_from_status CHECK (from_status IS NULL OR from_status IN (
        'BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
        'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW')),
    CONSTRAINT chk_appt_audit_to_status CHECK (to_status IS NULL OR to_status IN (
        'BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
        'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW'))
);

CREATE INDEX idx_appt_audit_appointment
    ON t_appointment_audit_event (appointment_id, seq);
CREATE INDEX idx_appt_audit_clinic
    ON t_appointment_audit_event (clinic_id, created_at);
