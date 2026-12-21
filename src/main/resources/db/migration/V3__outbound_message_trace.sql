-- 1. Inbound Messages (normalized, verified events + wamid dedup)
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

-- 2. Outbound Messages (single table for text, template, interactive)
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