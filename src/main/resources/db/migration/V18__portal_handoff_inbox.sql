-- Issue #37: clinic-portal human handoff inbox for reception.
--
-- The inbox itself reuses the issue #25 episodes (OPEN = WAITING,
-- ACKNOWLEDGED = IN_PROGRESS, CLOSED = RESOLVED), the issue #26 staff
-- actions/audit, and the inbound/outbound message logs — no second
-- handoff model. This migration adds only what the inbox needs that
-- did not exist:
--
--   * t_handoff_read_markers — per clinic user, per episode: when that
--     user last opened the thread. Unread count = inbound patient
--     messages received after the marker (or since just before the
--     episode opened when the user never opened it, so the triggering
--     message counts). Opening the thread, replying or resolving
--     advances the marker; it never moves backwards. One row per
--     (episode, user), so two receptionists have independent unread
--     counts and neither clears the other's inbox by reading.
--   * An outbound-by-patient index for the conversation history and
--     the inbox last-message preview (inbound already has
--     idx_inbound_clinic_phone_received from V13).
--
-- Rollback (manual, as with V5-V17):
--   DROP INDEX idx_outbound_clinic_phone_created;
--   DROP TABLE t_handoff_read_markers;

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

-- A user's markers within their clinic (inbox unread join).
CREATE INDEX idx_handoff_read_marker_user
    ON t_handoff_read_markers (clinic_id, user_id);

-- Conversation history / last outbound per patient, newest first.
CREATE INDEX idx_outbound_clinic_phone_created
    ON t_outbound_messages (clinic_id, to_phone, created_at DESC);
