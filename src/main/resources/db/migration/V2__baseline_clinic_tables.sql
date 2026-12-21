-- 1. Clinic Master (supports multiple clinics / WhatsApp numbers)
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

-- 2. Doctor Master (belongs to a clinic)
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

-- 3. Patient Master (scoped per clinic by phone)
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

-- 4. Slot Windows (capacity-based windows, e.g., 10:00–11:00 holds 4 patients)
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

-- 5. Appointment Master (expected-slot booking + overflow review)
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

-- 6. Chat Sessions (DB-backed state machine per clinic + patient)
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
