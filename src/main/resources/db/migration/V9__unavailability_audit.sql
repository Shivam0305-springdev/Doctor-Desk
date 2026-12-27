-- Issue #24: auditable record of doctor-unavailability actions (parent #13).
-- Who created/confirmed an unavailability, when, how many patients were
-- notified and how they responded. Audit rows carry ids, actor and counts
-- only: never the internal reason, patient names or phone numbers.
--
-- Rollback (manual, Flyway community has no undo):
--   DROP TABLE t_unavailability_audit_event;
--   ALTER TABLE t_doctor_unavailability DROP COLUMN confirmed_at;
--   ALTER TABLE t_doctor_unavailability DROP COLUMN confirmed_by;

ALTER TABLE t_doctor_unavailability
    ADD COLUMN confirmed_by VARCHAR(100),
    ADD COLUMN confirmed_at TIMESTAMPTZ;

CREATE TABLE t_unavailability_audit_event
(
    id                UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    seq               BIGINT GENERATED ALWAYS AS IDENTITY, -- stable trail order within one timestamp
    clinic_id         UUID        NOT NULL REFERENCES t_clinic_master (id),
    unavailability_id UUID        NOT NULL REFERENCES t_doctor_unavailability (id),
    event_type        VARCHAR(40) NOT NULL,
    -- CREATED | PREVIEWED | CONFIRMED | NOTIFICATIONS_ENQUEUED
    -- | PATIENT_RESCHEDULED | PATIENT_CANCELLED
    actor             VARCHAR(100), -- staff id, or 'patient' for patient responses
    appointment_id    UUID,         -- set for patient-response events only
    affected_count    INT,          -- affected patients/windows count where relevant
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_unavailability_audit_event_type CHECK (event_type IN (
        'CREATED', 'PREVIEWED', 'CONFIRMED', 'NOTIFICATIONS_ENQUEUED',
        'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED')),
    CONSTRAINT chk_unavailability_audit_count CHECK (affected_count IS NULL OR affected_count >= 0)
);

CREATE INDEX idx_unavailability_audit_record
    ON t_unavailability_audit_event (clinic_id, unavailability_id, created_at);
CREATE INDEX idx_unavailability_audit_appointment
    ON t_unavailability_audit_event (appointment_id)
    WHERE appointment_id IS NOT NULL;
