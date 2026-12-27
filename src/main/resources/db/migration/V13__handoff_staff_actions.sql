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
--   DROP TABLE t_handoff_staff_actions;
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

-- Audit trail per session / per episode, chronological.
CREATE INDEX idx_handoff_staff_action_session
    ON t_handoff_staff_actions (clinic_id, session_id, created_at);
CREATE INDEX idx_handoff_staff_action_episode
    ON t_handoff_staff_actions (episode_id, created_at);

-- Handoff queue: one clinic's HUMAN_HANDOFF sessions, oldest first.
CREATE INDEX idx_chat_sessions_handoff_queue
    ON t_chat_sessions (clinic_id, updated_at)
    WHERE state = 'HUMAN_HANDOFF';

-- Latest inbound per patient: queue last message + 24-hour window check.
CREATE INDEX idx_inbound_clinic_phone_received
    ON t_inbound_messages (clinic_id, from_phone, received_at DESC);
