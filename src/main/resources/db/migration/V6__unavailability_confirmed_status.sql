-- Issue #14: staff confirmation state for doctor unavailability.
--
-- The admin API preview leaves a record DRAFT and sends nothing; the explicit
-- confirmation step moves it to CONFIRMED exactly once. Notification enqueue
-- and dispatch (issue #16, template issue #23) then move CONFIRMED records to
-- NOTIFIED, so CONFIRMED must be distinguishable from both DRAFT (not yet
-- confirmed by staff) and NOTIFIED (patients already contacted). A duplicate
-- confirmation finds the record already CONFIRMED and changes nothing, which
-- is what prevents duplicate notifications.
--
-- Rollback (manual, as with V5): move any CONFIRMED rows back to DRAFT, then
--   ALTER TABLE t_doctor_unavailability DROP CONSTRAINT chk_unavailability_status;
--   ALTER TABLE t_doctor_unavailability ADD CONSTRAINT chk_unavailability_status
--       CHECK (status IN ('DRAFT', 'NOTIFIED', 'CLOSED'));

ALTER TABLE t_doctor_unavailability
    DROP CONSTRAINT chk_unavailability_status;

ALTER TABLE t_doctor_unavailability
    ADD CONSTRAINT chk_unavailability_status
        CHECK (status IN ('DRAFT', 'CONFIRMED', 'NOTIFIED', 'CLOSED'));
-- DRAFT | CONFIRMED | NOTIFIED | CLOSED
