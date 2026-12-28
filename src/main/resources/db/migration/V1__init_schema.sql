-- Issue #59: consolidated baseline schema.
--
-- Every CREATE TABLE / CREATE SEQUENCE that used to be spread across
-- V1-V19 lives here, verbatim (same columns, constraints, defaults and
-- indexes), in foreign-key dependency order. The later ALTER-only
-- migrations keep their original version numbers and filenames
-- (V5, V6, V8-V12, V15-V17, V19); the version gaps are the removed
-- create-table / seed scripts (old V1-V4, V7, V13, V14, V18), which
-- Flyway tolerates. No seed data runs from this folder: the old V4
-- pilot seed is gone and rich demo data is dev-profile only
-- (db/migration-dev, see docs/DEV_SEED.md).
--
-- Existing databases: this consolidation is a fresh-database baseline.
-- A database that already applied the old V1-V19 will fail Flyway
-- validation (missing/changed scripts); reset it (dev) or baseline it
-- at version 19 with `flyway baseline -baselineVersion=19` after
-- verifying its schema matches, as documented in docs/DEV_SEED.md.
-- There is no production database yet (pre-pilot), so reset is the
-- supported path.
--
-- ---------------------------------------------------------------------
-- Raw webhook payload log (was V1)
-- ---------------------------------------------------------------------
-- Stores raw webhook callbacks received from Meta for audit and replay.
CREATE SEQUENCE incoming_payload_log_seq START WITH 1 INCREMENT BY 1;

CREATE TABLE t_incoming_payload_log (
    id BIGINT NOT NULL PRIMARY KEY,
    incoming_payload BYTEA,
    is_payload_verified BOOLEAN,
    reason VARCHAR(255),
    payload_received_at TIMESTAMP,
    payload_verified_at TIMESTAMP
);

-- ---------------------------------------------------------------------
-- Clinic, doctor, patient, slot, appointment, chat session (was V2)
-- ---------------------------------------------------------------------
CREATE TABLE t_clinic_master
(
    id                 UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    name               VARCHAR(150) NOT NULL,
    wa_phone_number_id VARCHAR(64)  NOT NULL UNIQUE, -- Meta phone_number_id
    wa_display_phone   VARCHAR(20)  NOT NULL,        -- e.g. +9198XXXXXXXX
    timezone           VARCHAR(50)  NOT NULL DEFAULT 'Asia/Kolkata',
    slot_duration_mins INT          NOT NULL DEFAULT 15,
    is_active          BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE t_doctor_master
(
    id             UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    clinic_id      UUID         NOT NULL REFERENCES t_clinic_master (id),
    name           VARCHAR(150) NOT NULL,
    specialization VARCHAR(100),
    consult_mins   INT          NOT NULL DEFAULT 15, -- overrides clinic default if needed
    is_active      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_doctor_clinic ON t_doctor_master (clinic_id);

CREATE TABLE t_patient_master
(
    id         UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id  UUID        NOT NULL REFERENCES t_clinic_master (id),
    phone_e164 VARCHAR(20) NOT NULL,
    full_name  VARCHAR(150),
    opted_out  BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_patient_clinic_phone UNIQUE (clinic_id, phone_e164)
);

CREATE TABLE t_slot_windows
(
    id           UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id    UUID        NOT NULL REFERENCES t_clinic_master (id),
    doctor_id    UUID        NOT NULL REFERENCES t_doctor_master (id),
    slot_date    DATE        NOT NULL,
    window_code  VARCHAR(30) NOT NULL,           -- e.g. 'MORNING_10_11'
    start_time   TIME        NOT NULL,           -- clinic-local time
    end_time     TIME        NOT NULL,
    capacity     INT         NOT NULL DEFAULT 4,
    booked_count INT         NOT NULL DEFAULT 0,
    is_active    BOOLEAN     NOT NULL DEFAULT TRUE,
    version      BIGINT      NOT NULL DEFAULT 0, -- optimistic locking
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_slot_window UNIQUE (clinic_id, doctor_id, slot_date, window_code),
    CONSTRAINT chk_slot_capacity CHECK (capacity > 0 AND booked_count >= 0 AND booked_count <= capacity)
);

CREATE INDEX idx_slot_lookup ON t_slot_windows (clinic_id, doctor_id, slot_date) WHERE is_active = TRUE;

CREATE TABLE t_appointment_master
(
    id                 UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id          UUID        NOT NULL REFERENCES t_clinic_master (id),
    doctor_id          UUID        NOT NULL REFERENCES t_doctor_master (id),
    patient_id         UUID        NOT NULL REFERENCES t_patient_master (id),
    slot_window_id     UUID        NOT NULL REFERENCES t_slot_windows (id),
    queue_position     INT,          -- e.g. 1..4 inside the window
    expected_time_note VARCHAR(120), -- e.g. 'Expected ~10:30 AM (subject to queue)'
    status             VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
    -- BOOKED_EXPECTED | OVERFLOW_REVIEW | CONFIRMED | CANCELLED | COMPLETED | NO_SHOW
    notes              TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_appt_clinic_status ON t_appointment_master (clinic_id, status);
CREATE INDEX idx_appt_patient ON t_appointment_master (patient_id);
CREATE INDEX idx_appt_window ON t_appointment_master (slot_window_id);

CREATE TABLE t_chat_sessions
(
    id              UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id       UUID        NOT NULL REFERENCES t_clinic_master (id),
    patient_phone   VARCHAR(20) NOT NULL,
    state           VARCHAR(30) NOT NULL DEFAULT 'IDLE',
    -- IDLE | AWAITING_WINDOW | BOOKED_EXPECTED | HUMAN_HANDOFF | CANCELLED
    context_json    JSONB       NOT NULL DEFAULT '{}'::jsonb,
    last_inbound_at TIMESTAMPTZ, -- used to check 24h Meta session window
    version         BIGINT      NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_chat_session UNIQUE (clinic_id, patient_phone)
);

-- ---------------------------------------------------------------------
-- Inbound / outbound message trace (was V3)
-- ---------------------------------------------------------------------
CREATE TABLE t_inbound_messages
(
    id             UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    clinic_id      UUID         NOT NULL REFERENCES t_clinic_master (id),
    wamid          VARCHAR(128) NOT NULL UNIQUE, -- dedup retries
    from_phone     VARCHAR(20)  NOT NULL,
    msg_type       VARCHAR(30)  NOT NULL,        -- TEXT | INTERACTIVE | BUTTON | ...
    text_body      TEXT,
    interactive_id VARCHAR(100),                 -- button/list row id
    received_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE t_outbound_messages
(
    id              UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id       UUID        NOT NULL REFERENCES t_clinic_master (id),
    appointment_id  UUID REFERENCES t_appointment_master (id),
    to_phone        VARCHAR(20) NOT NULL,
    message_type    VARCHAR(30) NOT NULL, -- TEXT | TEMPLATE | INTERACTIVE
    idempotency_key VARCHAR(160),
    wamid           VARCHAR(128) UNIQUE,  -- populated once Meta accepts
    status          VARCHAR(30) NOT NULL DEFAULT 'PENDING',
    -- PENDING | SENT | DELIVERED | READ | FAILED
    payload_json    JSONB       NOT NULL,
    error_code      VARCHAR(50),
    error_message   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_outbound_idempotency UNIQUE (clinic_id, idempotency_key)
);

CREATE INDEX idx_outbound_status ON t_outbound_messages (status);
-- ---------------------------------------------------------------------
-- Doctor unavailability (was V5, issue #19)
-- ---------------------------------------------------------------------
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

-- ---------------------------------------------------------------------
-- Notification outbox (was V7, issue #16)
-- ---------------------------------------------------------------------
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

CREATE INDEX idx_notification_outbox_due
    ON t_notification_outbox (status, next_attempt_at, created_at);
CREATE INDEX idx_notification_outbox_clinic_status
    ON t_notification_outbox (clinic_id, status, created_at);
CREATE INDEX idx_notification_outbox_unavailability
    ON t_notification_outbox (unavailability_id, created_at);

-- ---------------------------------------------------------------------
-- Unavailability audit trail (was V9, issue #24)
-- ---------------------------------------------------------------------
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

-- ---------------------------------------------------------------------
-- Doctor schedule templates and clinic holidays (was V11, issue #32)
-- ---------------------------------------------------------------------
CREATE TABLE t_doctor_schedule
(
    id             UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id      UUID        NOT NULL REFERENCES t_clinic_master (id),
    doctor_id      UUID        NOT NULL REFERENCES t_doctor_master (id),
    day_of_week    VARCHAR(9)  NOT NULL, -- MONDAY .. SUNDAY (java.time.DayOfWeek)
    window_code    VARCHAR(30) NOT NULL, -- e.g. 'MORNING_10_11', copied to t_slot_windows
    start_time     TIME        NOT NULL, -- clinic-local time
    end_time       TIME        NOT NULL,
    capacity       INT         NOT NULL DEFAULT 4,
    effective_from DATE        NOT NULL,
    effective_to   DATE,                 -- NULL = open-ended
    is_active      BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_doctor_schedule_day CHECK (day_of_week IN
        ('MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY')),
    CONSTRAINT chk_doctor_schedule_window_code CHECK (char_length(trim(window_code)) BETWEEN 1 AND 30),
    CONSTRAINT chk_doctor_schedule_time_range CHECK (start_time < end_time),
    CONSTRAINT chk_doctor_schedule_capacity CHECK (capacity > 0),
    CONSTRAINT chk_doctor_schedule_effective_range CHECK
        (effective_to IS NULL OR effective_to >= effective_from)
);

CREATE INDEX idx_doctor_schedule_lookup
    ON t_doctor_schedule (clinic_id, doctor_id, day_of_week)
    WHERE is_active = TRUE;
CREATE INDEX idx_doctor_schedule_clinic
    ON t_doctor_schedule (clinic_id, doctor_id);

CREATE TABLE t_clinic_holiday
(
    id           UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id    UUID         NOT NULL REFERENCES t_clinic_master (id),
    holiday_date DATE         NOT NULL, -- clinic-local date
    name         VARCHAR(150) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_clinic_holiday UNIQUE (clinic_id, holiday_date),
    CONSTRAINT chk_clinic_holiday_name CHECK (char_length(trim(name)) BETWEEN 1 AND 150)
);

CREATE INDEX idx_clinic_holiday_lookup
    ON t_clinic_holiday (clinic_id, holiday_date);

-- ---------------------------------------------------------------------
-- Handoff episodes, staff contacts and notifications (was V12, issue #25)
-- ---------------------------------------------------------------------
--     idempotency_key is 'handoff:<episodeId>:<kind>:<escalationNumber>:
--     <staffContactId>' and is unique, and the same key is passed to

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

CREATE UNIQUE INDEX uq_handoff_episode_open
    ON t_handoff_episodes (clinic_id, patient_phone)
    WHERE status = 'OPEN';
CREATE INDEX idx_handoff_episode_escalation
    ON t_handoff_episodes (status, next_escalation_at);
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

CREATE INDEX idx_handoff_notification_due
    ON t_handoff_notifications (status, next_attempt_at, created_at);
CREATE INDEX idx_handoff_notification_episode
    ON t_handoff_notifications (episode_id, created_at);
CREATE INDEX idx_handoff_notification_clinic_status
    ON t_handoff_notifications (clinic_id, status, created_at);

-- ---------------------------------------------------------------------
-- Handoff staff actions (was V13, issue #26)
-- ---------------------------------------------------------------------
-- Issue #26: staff takeover, staff reply and return-to-bot.
--
-- Issue #25 made staff aware that a patient is waiting (episodes +
-- alerts). This migration adds the audit trail for what staff then do
-- about it, so no takeover, reply or return-to-bot is a silent state
-- change:
--
--   * t_handoff_staff_actions — one row per staff action on a handoff
--     session: TAKEOVER (staff claimed the chat; also recorded when a
--     staff reply implicitly takes over an unacknowledged episode),
--     STAFF_REPLY (a WhatsApp message sent to the patient from the
--     clinic number) and RETURN_TO_BOT (session back to IDLE, patient
--     notified). Every row carries the actor (the X-Admin-Actor header
--     under the pilot admin key; proper per-user auth is issue #33) and
--     timestamps.
--   * Reply/return rows are inserted PENDING before the WhatsApp send
--     and completed SENT/FAILED with the outbound row link and Meta's
--     error, so a failed staff reply is visible and retryable with the
--     same Idempotency-Key instead of disappearing. The unique
--     (clinic, session, action, idempotency_key) constraint plus the
--     derived t_outbound_messages key ('staff-reply:<sessionId>:<key>' /
--     'return-to-bot:<sessionId>:<key>') make a retried request send
--     exactly once.
--   * message_text snapshots the staff reply (or the return-to-bot
--     notice) for the staff audit view. It is patient-visible content
--     already sent on WhatsApp; it is never written to application logs.
--   * episode_id is nullable: a session can be in HUMAN_HANDOFF without
--     a live episode (entered before V12, or its episode already
--     closed), and staff must still be able to reply / return it.
--
-- Also indexes the handoff queue scan (sessions in HUMAN_HANDOFF for one
-- clinic, oldest waiting first) and the latest-inbound lookup behind the
-- queue's last message and the 24-hour customer-service window check.
--
-- Rollback (manual, as with V5-V12):
--   DROP INDEX idx_chat_sessions_handoff_queue;
--   DROP INDEX idx_inbound_clinic_phone_received;

CREATE TABLE t_handoff_staff_actions
(
    id                      UUID PRIMARY KEY      DEFAULT gen_random_uuid(),
    seq                     BIGINT GENERATED ALWAYS AS IDENTITY, -- deterministic audit order
    clinic_id               UUID         NOT NULL REFERENCES t_clinic_master (id),
    session_id              UUID         NOT NULL REFERENCES t_chat_sessions (id),
    episode_id              UUID REFERENCES t_handoff_episodes (id),
    patient_phone           VARCHAR(20)  NOT NULL, -- snapshot, staff view only
    action                  VARCHAR(30)  NOT NULL,
    -- TAKEOVER | STAFF_REPLY | RETURN_TO_BOT
    actor                   VARCHAR(150) NOT NULL, -- X-Admin-Actor under the pilot admin key
    idempotency_key         VARCHAR(100),          -- client Idempotency-Key; NULL for implicit takeover
    outbound_idempotency_key VARCHAR(160),         -- derived t_outbound_messages key (reply/return)
    outbound_message_id     UUID REFERENCES t_outbound_messages (id),
    status                  VARCHAR(20)  NOT NULL,
    -- RECORDED (takeover) | PENDING (send in flight) | SENT | FAILED
    message_text            TEXT,                  -- staff reply / return notice snapshot
    error_code              VARCHAR(50),
    error_message           TEXT,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    completed_at            TIMESTAMPTZ,           -- when the send outcome was recorded
    CONSTRAINT uq_handoff_staff_action_idempotency
        UNIQUE (clinic_id, session_id, action, idempotency_key),
    CONSTRAINT chk_handoff_staff_action_action
        CHECK (action IN ('TAKEOVER', 'STAFF_REPLY', 'RETURN_TO_BOT')),
    CONSTRAINT chk_handoff_staff_action_status
        CHECK (status IN ('RECORDED', 'PENDING', 'SENT', 'FAILED')),
    CONSTRAINT chk_handoff_staff_action_actor
        CHECK (char_length(trim(actor)) BETWEEN 1 AND 150)
);

CREATE INDEX idx_handoff_staff_action_session
    ON t_handoff_staff_actions (clinic_id, session_id, created_at);
CREATE INDEX idx_handoff_staff_action_episode
    ON t_handoff_staff_actions (episode_id, created_at);
CREATE INDEX idx_chat_sessions_handoff_queue
    ON t_chat_sessions (clinic_id, updated_at)
    WHERE state = 'HUMAN_HANDOFF';
CREATE INDEX idx_inbound_clinic_phone_received
    ON t_inbound_messages (clinic_id, from_phone, received_at DESC);

-- ---------------------------------------------------------------------
-- Clinic auth / RBAC (was V14, issue #33)
-- ---------------------------------------------------------------------
CREATE TABLE t_clinic_user
(
    id                    UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id             UUID         NOT NULL REFERENCES t_clinic_master (id),
    name                  VARCHAR(150) NOT NULL,
    email                 VARCHAR(254), -- stored lower-cased
    phone                 VARCHAR(20),  -- E.164, e.g. +9198XXXXXXXX
    password_hash         VARCHAR(100) NOT NULL, -- BCrypt ($2a$...)
    role                  VARCHAR(20)  NOT NULL, -- ADMIN | RECEPTION | DOCTOR
    doctor_id             UUID REFERENCES t_doctor_master (id),
    active                BOOLEAN      NOT NULL DEFAULT TRUE,
    last_login_at         TIMESTAMPTZ,
    failed_login_attempts INT          NOT NULL DEFAULT 0,
    locked_until          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_clinic_user_role CHECK (role IN ('ADMIN', 'RECEPTION', 'DOCTOR')),
    CONSTRAINT chk_clinic_user_login_id CHECK (email IS NOT NULL OR phone IS NOT NULL),
    CONSTRAINT chk_clinic_user_doctor_link CHECK (
        (role = 'DOCTOR' AND doctor_id IS NOT NULL)
            OR (role <> 'DOCTOR' AND doctor_id IS NULL)),
    CONSTRAINT chk_clinic_user_failed_attempts CHECK (failed_login_attempts >= 0)
);

CREATE UNIQUE INDEX uq_clinic_user_email
    ON t_clinic_user (lower(email)) WHERE email IS NOT NULL;
CREATE UNIQUE INDEX uq_clinic_user_phone
    ON t_clinic_user (phone) WHERE phone IS NOT NULL;
CREATE INDEX idx_clinic_user_clinic ON t_clinic_user (clinic_id, active);

CREATE TABLE t_clinic_refresh_token
(
    id             UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    user_id        UUID         NOT NULL REFERENCES t_clinic_user (id),
    clinic_id      UUID         NOT NULL REFERENCES t_clinic_master (id),
    family_id      UUID         NOT NULL, -- one login session's rotation chain
    token_hash     VARCHAR(64)  NOT NULL UNIQUE, -- SHA-256 hex of the opaque token
    expires_at     TIMESTAMPTZ  NOT NULL,
    revoked_at     TIMESTAMPTZ,
    replaced_by_id UUID REFERENCES t_clinic_refresh_token (id),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_clinic_refresh_user
    ON t_clinic_refresh_token (user_id, revoked_at);
CREATE INDEX idx_clinic_refresh_family
    ON t_clinic_refresh_token (family_id);

CREATE TABLE t_clinic_password_reset_token
(
    id         UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    user_id    UUID         NOT NULL REFERENCES t_clinic_user (id),
    clinic_id  UUID         NOT NULL REFERENCES t_clinic_master (id),
    token_hash VARCHAR(64)  NOT NULL UNIQUE, -- SHA-256 hex
    expires_at TIMESTAMPTZ  NOT NULL,
    used_at    TIMESTAMPTZ,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_clinic_reset_user
    ON t_clinic_password_reset_token (user_id, used_at);

CREATE TABLE t_clinic_auth_audit
(
    id            UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    seq           BIGINT GENERATED ALWAYS AS IDENTITY, -- stable trail order
    clinic_id     UUID REFERENCES t_clinic_master (id),
    user_id       UUID REFERENCES t_clinic_user (id),
    actor_user_id UUID REFERENCES t_clinic_user (id), -- who did it, for user/role changes
    event_type    VARCHAR(40) NOT NULL,
    -- LOGIN_SUCCEEDED | LOGIN_FAILED | ACCOUNT_LOCKED | LOGOUT
    -- | REFRESH_ROTATED | REFRESH_REJECTED
    -- | PASSWORD_RESET_REQUESTED | PASSWORD_RESET_COMPLETED
    -- | USER_CREATED | ROLE_CHANGED | USER_DEACTIVATED
    detail        VARCHAR(200), -- ids / old->new role only, never secrets or PII
    remote_addr   VARCHAR(64),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_clinic_auth_audit_event CHECK (event_type IN (
        'LOGIN_SUCCEEDED', 'LOGIN_FAILED', 'ACCOUNT_LOCKED', 'LOGOUT',
        'REFRESH_ROTATED', 'REFRESH_REJECTED',
        'PASSWORD_RESET_REQUESTED', 'PASSWORD_RESET_COMPLETED',
        'USER_CREATED', 'ROLE_CHANGED', 'USER_DEACTIVATED'))
);

CREATE INDEX idx_clinic_auth_audit_clinic
    ON t_clinic_auth_audit (clinic_id, created_at);
CREATE INDEX idx_clinic_auth_audit_user
    ON t_clinic_auth_audit (user_id, created_at);

-- ---------------------------------------------------------------------
-- Portal appointment audit trail (was V15, issue #34)
-- ---------------------------------------------------------------------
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

-- ---------------------------------------------------------------------
-- Portal handoff read markers (was V18, issue #37)
-- ---------------------------------------------------------------------
CREATE TABLE t_handoff_read_markers
(
    episode_id   UUID        NOT NULL REFERENCES t_handoff_episodes (id),
    clinic_id    UUID        NOT NULL REFERENCES t_clinic_master (id),
    user_id      UUID        NOT NULL REFERENCES t_clinic_user (id),
    last_read_at TIMESTAMPTZ NOT NULL, -- inbound received_at up to here is read
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_handoff_read_marker PRIMARY KEY (episode_id, user_id)
);

CREATE INDEX idx_handoff_read_marker_user
    ON t_handoff_read_markers (clinic_id, user_id);
CREATE INDEX idx_outbound_clinic_phone_created
    ON t_outbound_messages (clinic_id, to_phone, created_at DESC);

-- ---------------------------------------------------------------------
-- Portal directory / DPDP audit trail (was V19, issue #38)
-- ---------------------------------------------------------------------
CREATE TABLE t_portal_directory_audit_event
(
    id            UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    seq           BIGINT GENERATED ALWAYS AS IDENTITY, -- stable trail order
    clinic_id     UUID        NOT NULL REFERENCES t_clinic_master (id),
    actor_user_id UUID REFERENCES t_clinic_user (id), -- NULL = patient STOP/START
    actor_name    VARCHAR(150), -- display name at action time; NULL for patient events
    actor_role    VARCHAR(20) NOT NULL, -- ADMIN | RECEPTION | DOCTOR | PATIENT
    event_type    VARCHAR(40) NOT NULL,
    -- PATIENT_UPDATED | PATIENT_MERGED | PATIENT_OPT_OUT_CHANGED
    -- | CLINIC_PROFILE_UPDATED | EXPORT_PATIENTS | EXPORT_APPOINTMENTS
    entity_id     UUID, -- patient or clinic id the event is about
    detail        VARCHAR(300), -- field names / counts only, never PII
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_directory_audit_event CHECK (event_type IN (
        'PATIENT_UPDATED', 'PATIENT_MERGED', 'PATIENT_OPT_OUT_CHANGED',
        'CLINIC_PROFILE_UPDATED', 'EXPORT_PATIENTS', 'EXPORT_APPOINTMENTS')),
    CONSTRAINT chk_directory_audit_role CHECK (actor_role IN (
        'ADMIN', 'RECEPTION', 'DOCTOR', 'PATIENT'))
);

CREATE INDEX idx_directory_audit_clinic
    ON t_portal_directory_audit_event (clinic_id, created_at);
CREATE INDEX idx_directory_audit_entity
    ON t_portal_directory_audit_event (entity_id, seq);
