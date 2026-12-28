-- Issue #59: the CREATE TABLE statement(s) from this script moved verbatim
-- into the V1__init_schema.sql baseline; only the ALTERs remain here.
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
