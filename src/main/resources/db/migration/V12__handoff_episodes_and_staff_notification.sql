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
--   DROP TABLE t_handoff_notifications;
--   DROP TABLE t_handoff_episodes;
--   DROP TABLE t_clinic_notification_contacts;
--   ALTER TABLE t_clinic_master DROP COLUMN handoff_escalation_minutes;

ALTER TABLE t_clinic_master
    ADD COLUMN handoff_escalation_minutes INT NOT NULL DEFAULT 15;
ALTER TABLE t_clinic_master
    ADD CONSTRAINT chk_clinic_handoff_escalation_minutes
        CHECK (handoff_escalation_minutes BETWEEN 1 AND 1440);

CREATE TABLE t_clinic_notification_contacts
(
    id         UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    clinic_id  UUID         NOT NULL REFERENCES t_clinic_master (id),
    label      VARCHAR(150) NOT NULL, -- e.g. 'Reception desk'
    phone_e164 VARCHAR(20)  NOT NULL, -- staff WhatsApp number, e.g. +9198XXXXXXXX
    is_active  BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_clinic_notification_contact UNIQUE (clinic_id, phone_e164),
    CONSTRAINT chk_clinic_notification_contact_label
        CHECK (char_length(trim(label)) BETWEEN 1 AND 150),
    CONSTRAINT chk_clinic_notification_contact_phone
        CHECK (phone_e164 ~ '^\+[0-9]{7,15}$')
);

CREATE INDEX idx_clinic_notification_contacts_active
    ON t_clinic_notification_contacts (clinic_id)
    WHERE is_active = TRUE;

CREATE TABLE t_handoff_episodes
(
    id                      UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    clinic_id               UUID         NOT NULL REFERENCES t_clinic_master (id),
    patient_id              UUID         NOT NULL REFERENCES t_patient_master (id),
    patient_phone           VARCHAR(20)  NOT NULL, -- snapshot, full only in the staff message
    patient_name            VARCHAR(150),          -- snapshot; NULL when unknown
    reason                  VARCHAR(30)  NOT NULL,
    -- RECEPTION_COMMAND | UNRECOGNISED_TEXT | UNSUPPORTED_MEDIA | EMERGENCY
    last_message_summary    TEXT,                  -- truncated snapshot for staff context
    active_appointment_id   UUID REFERENCES t_appointment_master (id),
    appointment_summary     VARCHAR(300),          -- snapshot; NULL when no active appointment
    status                  VARCHAR(20)  NOT NULL DEFAULT 'OPEN',
    -- OPEN | ACKNOWLEDGED | CLOSED
    opened_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    last_patient_message_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    escalation_count        INT          NOT NULL DEFAULT 0,
    next_escalation_at      TIMESTAMPTZ,           -- NULL once acknowledged/closed
    acknowledged_at         TIMESTAMPTZ,
    acknowledged_by         VARCHAR(150),
    closed_at               TIMESTAMPTZ,
    close_reason            VARCHAR(50),           -- PATIENT_LEFT_HANDOFF | HANDOFF_TIMEOUT
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_handoff_episode_reason
        CHECK (reason IN ('RECEPTION_COMMAND', 'UNRECOGNISED_TEXT', 'UNSUPPORTED_MEDIA', 'EMERGENCY')),
    CONSTRAINT chk_handoff_episode_status
        CHECK (status IN ('OPEN', 'ACKNOWLEDGED', 'CLOSED')),
    CONSTRAINT chk_handoff_episode_escalations CHECK (escalation_count >= 0)
);

-- Exactly one OPEN episode per patient per clinic: the database backstop
-- behind "notify once per handoff episode". An ACKNOWLEDGED episode does
-- not block a fresh alert (e.g. staff acknowledged an emergency alert and
-- the patient later enters HUMAN_HANDOFF, or sends another emergency
-- message while acknowledged); closing on handoff exit covers both.
CREATE UNIQUE INDEX uq_handoff_episode_open
    ON t_handoff_episodes (clinic_id, patient_phone)
    WHERE status = 'OPEN';

-- Escalation scan: open episodes whose re-notify time has arrived.
CREATE INDEX idx_handoff_episode_escalation
    ON t_handoff_episodes (status, next_escalation_at);
-- Admin list: one clinic's episodes, newest first.
CREATE INDEX idx_handoff_episode_clinic
    ON t_handoff_episodes (clinic_id, status, opened_at);

CREATE TABLE t_handoff_notifications
(
    id                UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    episode_id        UUID        NOT NULL REFERENCES t_handoff_episodes (id),
    clinic_id         UUID        NOT NULL REFERENCES t_clinic_master (id),
    staff_contact_id  UUID REFERENCES t_clinic_notification_contacts (id),
    recipient_phone   VARCHAR(20), -- snapshot; NULL only for the no-staff-contact failure row
    kind              VARCHAR(20) NOT NULL, -- INITIAL | ESCALATION
    escalation_number INT         NOT NULL DEFAULT 0, -- 0 = initial, 1.. = escalations
    idempotency_key   VARCHAR(160) NOT NULL,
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
    CONSTRAINT uq_handoff_notification_key UNIQUE (idempotency_key),
    CONSTRAINT uq_handoff_notification_episode_contact
        UNIQUE (episode_id, staff_contact_id, kind, escalation_number),
    CONSTRAINT chk_handoff_notification_kind
        CHECK (kind IN ('INITIAL', 'ESCALATION')),
    CONSTRAINT chk_handoff_notification_status
        CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED')),
    CONSTRAINT chk_handoff_notification_attempts CHECK (attempts >= 0),
    CONSTRAINT chk_handoff_notification_escalation CHECK (escalation_number >= 0)
);

-- Dispatch claim scan: due QUEUED rows, oldest first.
CREATE INDEX idx_handoff_notification_due
    ON t_handoff_notifications (status, next_attempt_at, created_at);
-- Admin visibility: failures and all notifications of one episode/clinic.
CREATE INDEX idx_handoff_notification_episode
    ON t_handoff_notifications (episode_id, created_at);
CREATE INDEX idx_handoff_notification_clinic_status
    ON t_handoff_notifications (clinic_id, status, created_at);
