-- Issue #33: clinic authentication and role-based access.
--
--   * t_clinic_user — one login per clinic staff member. Passwords are
--     stored only as BCrypt hashes. Email and phone are globally unique
--     (when present) because the frontend logs in with email/phone +
--     password and the clinic (tenant) is resolved from the account,
--     never supplied by the client. A DOCTOR user is bound to exactly
--     one t_doctor_master row; ADMIN/RECEPTION users have no doctor_id.
--     failed_login_attempts / locked_until implement account lockout.
--   * t_clinic_refresh_token — rotating refresh tokens. Only the
--     SHA-256 hash of the opaque token is stored, so a database leak
--     does not leak usable tokens. Rotation links each token to its
--     replacement (replaced_by_id) inside a token family; presenting an
--     already-rotated/revoked token revokes the whole family (reuse
--     detection). Logout and password reset revoke rows here.
--   * t_clinic_password_reset_token — single-use, short-lived reset
--     tokens, again stored only as SHA-256 hashes.
--   * t_clinic_auth_audit — login, failed login, lockout, logout,
--     refresh, password-reset and user/role-change events. Rows carry
--     ids and the event type only: never passwords, tokens, or the
--     login identifier that was attempted.
--
-- Rollback (manual, as with V5-V13):
--   DROP TABLE t_clinic_auth_audit;
--   DROP TABLE t_clinic_password_reset_token;
--   DROP TABLE t_clinic_refresh_token;
--   DROP TABLE t_clinic_user;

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

-- Login identifiers resolve the tenant, so they are unique across clinics.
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
