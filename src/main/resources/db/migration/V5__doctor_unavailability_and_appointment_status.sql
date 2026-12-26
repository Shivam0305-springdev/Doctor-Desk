-- Issue #19: doctor unavailability schema, slot-window availability, and the
-- RESCHEDULE_REQUIRED appointment status (parent feature: issue #13).
--
-- Rollback (Flyway community edition has no undo migrations and this project
-- has no U*.sql convention, so reverse manually if ever needed):
--   ALTER TABLE t_appointment_master DROP CONSTRAINT chk_appointment_status;
--   DROP INDEX idx_appt_reschedule_required;
--   DROP INDEX idx_slot_available_lookup;
--   ALTER TABLE t_slot_windows DROP CONSTRAINT chk_slot_window_availability;
--   ALTER TABLE t_slot_windows DROP CONSTRAINT chk_slot_window_status;
--   ALTER TABLE t_slot_windows DROP COLUMN status;
--   ALTER TABLE t_slot_windows DROP COLUMN is_available;
--   DROP TABLE t_doctor_unavailability;

-- 1. Doctor unavailability windows (full day = NULL time range)
CREATE TABLE t_doctor_unavailability
(
    id               UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id        UUID        NOT NULL REFERENCES t_clinic_master (id),
    doctor_id        UUID        NOT NULL REFERENCES t_doctor_master (id),
    unavailable_date DATE        NOT NULL, -- clinic-local date
    from_time        TIME,                 -- NULL (with to_time) = full day
    to_time          TIME,
    kind             VARCHAR(20) NOT NULL DEFAULT 'BREAK',
    -- BREAK | LEAVE
    reason_internal  TEXT,                 -- internal only, never sent to patients
    status           VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
    -- DRAFT | NOTIFIED | CLOSED
    created_by       VARCHAR(100),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_unavailability_kind CHECK (kind IN ('BREAK', 'LEAVE')),
    CONSTRAINT chk_unavailability_status CHECK (status IN ('DRAFT', 'NOTIFIED', 'CLOSED')),
    CONSTRAINT chk_unavailability_time_range CHECK (
        (from_time IS NULL AND to_time IS NULL)
            OR (from_time IS NOT NULL AND to_time IS NOT NULL AND from_time < to_time)
        )
);

CREATE INDEX idx_doctor_unavailability_doctor_date
    ON t_doctor_unavailability (clinic_id, doctor_id, unavailable_date);
CREATE INDEX idx_doctor_unavailability_open
    ON t_doctor_unavailability (clinic_id, unavailable_date)
    WHERE status <> 'CLOSED';

-- 2. Slot-window availability: is_available + status alongside the existing
--    is_active flag (kept for compatibility; booking checks all three).
ALTER TABLE t_slot_windows
    ADD COLUMN is_available BOOLEAN     NOT NULL DEFAULT TRUE,
    ADD COLUMN status       VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE';
-- AVAILABLE | BLOCKED | UNAVAILABLE | CANCELLED

-- Backfill from the pre-existing active flag so inactive windows stay unbookable.
UPDATE t_slot_windows
SET is_available = is_active,
    status       = CASE WHEN is_active THEN 'AVAILABLE' ELSE 'BLOCKED' END;

ALTER TABLE t_slot_windows
    ADD CONSTRAINT chk_slot_window_status
        CHECK (status IN ('AVAILABLE', 'BLOCKED', 'UNAVAILABLE', 'CANCELLED')),
    ADD CONSTRAINT chk_slot_window_availability
        CHECK ((is_available = TRUE AND status = 'AVAILABLE')
            OR (is_available = FALSE AND status <> 'AVAILABLE'));

CREATE INDEX idx_slot_available_lookup
    ON t_slot_windows (clinic_id, doctor_id, slot_date)
    WHERE is_active = TRUE AND is_available = TRUE AND status = 'AVAILABLE';

-- 3. Appointment status: add RESCHEDULE_REQUIRED and constrain the column to
--    the known status model (previously free text with a comment only).
ALTER TABLE t_appointment_master
    ADD CONSTRAINT chk_appointment_status
        CHECK (status IN ('BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
                          'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW'));

CREATE INDEX idx_appt_reschedule_required
    ON t_appointment_master (clinic_id, doctor_id)
    WHERE status = 'RESCHEDULE_REQUIRED';
