-- Issue #18: track non-responders and failed patient notices.
--
-- The outbox (V7) gains a notice kind so each affected appointment can hold
-- exactly one INITIAL notice and exactly one REMINDER notice: a patient who
-- has not rescheduled or cancelled within the configured reminder delay
-- (notifications.reminder.delay-seconds, default 3h) is reminded once
-- through the same rate-limited dispatch path, then stays on the
-- receptionist follow-up list in the pending-decision
-- (RESCHEDULE_REQUIRED) state. Nothing here auto-cancels an appointment.
--
-- Idempotency: the reminder key is
-- 'unavail-reminder:<unavailabilityId>:<appointmentId>', distinct from the
-- initial 'unavail:<unavailabilityId>:<appointmentId>' key, so the
-- idempotent outbound path sends the reminder instead of deduplicating it
-- against the first notice, while retried reminder scheduling/dispatch
-- still cannot send it twice (unique key + the
-- (unavailability, appointment, notice_kind) constraint below).
--
-- SKIPPED is the terminal outcome for a notice whose patient already
-- decided before dispatch: recorded, never sent, and not a delivery
-- failure, so it stays off the manual follow-up list.
--
-- Rollback (manual, as with V5-V7):
--   DROP INDEX idx_notification_outbox_follow_up;
--   DROP INDEX idx_notification_outbox_reminder_due;
--   ALTER TABLE t_notification_outbox
--       DROP CONSTRAINT uq_notification_outbox_appointment_kind,
--       DROP CONSTRAINT chk_notification_outbox_kind,
--       DROP COLUMN notice_kind;
--   ALTER TABLE t_notification_outbox DROP CONSTRAINT chk_notification_outbox_status;
--   ALTER TABLE t_notification_outbox ADD CONSTRAINT chk_notification_outbox_status
--       CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED'));
--   ALTER TABLE t_notification_outbox ADD CONSTRAINT uq_notification_outbox_appointment
--       UNIQUE (unavailability_id, appointment_id);
-- (Rollback after reminders exist first requires deleting REMINDER rows.)

ALTER TABLE t_notification_outbox
    ADD COLUMN notice_kind VARCHAR(20) NOT NULL DEFAULT 'INITIAL';
-- INITIAL | REMINDER (existing V7 rows are all initial notices)

ALTER TABLE t_notification_outbox
    ADD CONSTRAINT chk_notification_outbox_kind
        CHECK (notice_kind IN ('INITIAL', 'REMINDER'));

-- One initial + one reminder per affected appointment, replacing the
-- V7 one-notice-per-appointment constraint.
ALTER TABLE t_notification_outbox
    DROP CONSTRAINT uq_notification_outbox_appointment;
ALTER TABLE t_notification_outbox
    ADD CONSTRAINT uq_notification_outbox_appointment_kind
        UNIQUE (unavailability_id, appointment_id, notice_kind);

ALTER TABLE t_notification_outbox
    DROP CONSTRAINT chk_notification_outbox_status;
ALTER TABLE t_notification_outbox
    ADD CONSTRAINT chk_notification_outbox_status
        CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED', 'SKIPPED'));

-- Reminder scan: delivered initial notices past the reminder delay.
CREATE INDEX idx_notification_outbox_reminder_due
    ON t_notification_outbox (notice_kind, status, sent_at);
-- Receptionist follow-up list: one clinic's notices by kind/status.
CREATE INDEX idx_notification_outbox_follow_up
    ON t_notification_outbox (clinic_id, notice_kind, status, appointment_date);
