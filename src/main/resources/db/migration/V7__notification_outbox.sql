-- Issue #16: outbox queue for doctor-unavailability patient notifications.
--
-- Confirmation (issue #14) enqueues one row per affected appointment in the
-- same transaction that marks the unavailability NOTIFIED, so a confirmed
-- unavailability can never lose its notifications and a rolled-back
-- confirmation enqueues nothing. The dispatcher claims QUEUED rows in
-- bounded, rate-limited batches and sends the approved Utility template
-- (issue #23) through the idempotent outbound path.
--
-- Idempotency: idempotency_key is 'unavail:<unavailabilityId>:<appointmentId>'
-- and is unique, so retrying confirmation or enqueue can never create a
-- second notice for the same appointment. The same key is passed to
-- t_outbound_messages, so retrying dispatch cannot send twice either.
--
-- Delivery outcomes are persisted here (SENT / FAILED with attempts and the
-- last error) so failed or undeliverable notices stay queryable for manual
-- follow-up instead of disappearing into a log line.
--
-- Rollback (manual, as with V5/V6): DROP TABLE t_notification_outbox;

CREATE TABLE t_notification_outbox
(
    id                UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id         UUID        NOT NULL REFERENCES t_clinic_master (id),
    unavailability_id UUID        NOT NULL REFERENCES t_doctor_unavailability (id),
    appointment_id    UUID        NOT NULL REFERENCES t_appointment_master (id),
    idempotency_key   VARCHAR(160) NOT NULL,
    -- Snapshot of what the template needs, taken at enqueue time, so dispatch
    -- does not depend on the appointment/window rows staying unchanged.
    recipient_phone   VARCHAR(20) NOT NULL,
    doctor_name       VARCHAR(150) NOT NULL,
    appointment_date  DATE        NOT NULL,
    window_start      TIME        NOT NULL,
    window_end        TIME        NOT NULL,
    status            VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    -- QUEUED | SENDING | SENT | FAILED
    attempts          INT         NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    claimed_at        TIMESTAMPTZ,
    sent_at           TIMESTAMPTZ,
    last_error_code   VARCHAR(50),
    last_error_message TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_notification_outbox_key UNIQUE (idempotency_key),
    CONSTRAINT uq_notification_outbox_appointment UNIQUE (unavailability_id, appointment_id),
    CONSTRAINT chk_notification_outbox_status
        CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED')),
    CONSTRAINT chk_notification_outbox_attempts CHECK (attempts >= 0)
);

-- Dispatcher claim scan: due QUEUED rows, oldest first.
CREATE INDEX idx_notification_outbox_due
    ON t_notification_outbox (status, next_attempt_at, created_at);
-- Manual follow-up: failures per clinic, and all notices of one unavailability.
CREATE INDEX idx_notification_outbox_clinic_status
    ON t_notification_outbox (clinic_id, status, created_at);
CREATE INDEX idx_notification_outbox_unavailability
    ON t_notification_outbox (unavailability_id, created_at);
