# Clinic authentication & RBAC (issue #33)

Clinic staff log in to the DoctorDesk frontend with per-user accounts.
The tenant (clinic) and role always come from the signed access token —
**no endpoint trusts a client-supplied `clinic_id`**. The pilot shared
admin API key keeps working as a bootstrap/ops channel (see below).

## How the frontend logs in

```http
POST /api/auth/login
{ "identifier": "reception@clinic.example", "password": "..." }
```
`identifier` is the user's email **or** phone (E.164 or 10-digit Indian
number). Response:

```json
{
  "accessToken": "<JWT>",
  "refreshToken": "<opaque>",
  "tokenType": "Bearer",
  "expiresIn": 900,
  "user": { "id": "...", "clinicId": "...", "name": "...",
            "email": "...", "phone": "...", "role": "RECEPTION",
            "doctorId": null, "active": true }
}
```

- Send `Authorization: Bearer <accessToken>` on every API call. The
  access token is short-lived (15 min default) and carries `sub`
  (user id), `clinic_id`, `role` (`ADMIN` / `RECEPTION` / `DOCTOR`)
  and `doctor_id` (DOCTOR users only). Never send a `clinic_id` in a
  body; portal APIs derive it from the token.
- On 401 from an expired access token, rotate:
  `POST /api/auth/refresh { "refreshToken": "..." }` → a **new** token
  pair. Discard the old refresh token immediately — presenting an
  already-rotated token is treated as theft and revokes the whole
  session family. Refresh tokens live 14 days by default, are stored
  only as SHA-256 hashes, and are revocable.
- `POST /api/auth/logout { "refreshToken": "..." }` → 204, revokes it.
- `GET /api/auth/me` → the logged-in user.
- Store the refresh token in a safe place (it is the long-lived
  credential) and never log either token.

Errors are RFC 9457 `application/problem+json`. Login failures are a
generic 401 (no account-existence leak), 423 when the account is
locked after repeated failures, 429 when the per-IP login rate limit
trips.

## Password reset

```http
POST /api/auth/password-reset/request { "identifier": "..." }   → always 202
POST /api/auth/password-reset/confirm { "token": "...", "newPassword": "..." } → 204
```

The token is single-use, expires in 30 min (default), and is stored
only as a hash. Completing a reset revokes every refresh token of the
user. Delivery today goes through the existing WhatsApp outbound
abstraction to the user's phone (set `AUTH_PASSWORD_RESET_BASE_URL` to
the frontend origin so the message contains a
`/reset-password?token=...` link). Known caveats:

- A free-form WhatsApp text only delivers inside Meta's 24-hour
  customer-service window; an approved Utility template is the
  production follow-up (see `docs/WHATSAPP_TEMPLATES.md`).
- The outbound message row retains the message text, so the token
  exists in `t_outbound_messages` until that row ages out — mitigated
  by the short expiry and single use.
- Email-only users cannot be reached until an email provider is
  plugged in behind `PasswordResetDelivery`; the request still answers
  202 and the gap is logged (without the token).

## Roles

| Role | Can |
|---|---|
| `ADMIN` | Everything in own clinic, incl. managing clinic users/roles |
| `RECEPTION` | Own clinic's appointments/slots/schedules/handoffs; no user management |
| `DOCTOR` | Read-only on the admin API; portal APIs must use `ClinicPrincipal.assertCanManageDoctor` so a doctor only manages their own schedule |

Cross-clinic access answers **404** (another clinic's ids are not
confirmable); role denial answers **403**. Later portal endpoints
should use `@PreAuthorize` plus `ClinicPrincipal.requireRole(...)` /
`assertSameClinic(...)` / `assertCanManageDoctor(...)`; the service
layer re-checks the same rules.

## User management

Portal (clinic from token, ADMIN only):

```http
POST  /api/clinic/users                    {name, email?, phone?, password, role, doctorId?}
GET   /api/clinic/users
GET   /api/clinic/users/{userId}
PATCH /api/clinic/users/{userId}/role      {role, doctorId?}
POST  /api/clinic/users/{userId}/deactivate
```

Email/phone must be globally unique (they resolve the tenant at
login). `DOCTOR` users must link a `doctorId` of the same clinic;
other roles must not carry one. Role changes and deactivation are
audited (`t_clinic_auth_audit`) and revoke the target's refresh
tokens.

## Seeding the first ADMIN

Either path works; both are audited as `USER_CREATED`:

1. **Environment bootstrap** — set once, restart, then remove the
   password from the environment:
   `AUTH_BOOTSTRAP_CLINIC_ID`, `AUTH_BOOTSTRAP_EMAIL` (or
   `AUTH_BOOTSTRAP_PHONE`), `AUTH_BOOTSTRAP_PASSWORD`, optional
   `AUTH_BOOTSTRAP_NAME`. Idempotent: an existing login is never
   overwritten.
2. **Pilot admin API** — with the shared key:
   `POST /api/admin/clinics/<clinicId>/users` with
   `X-Admin-Api-Key: <ADMIN_API_KEY>` and the create-user body above
   (`GET` on the same path lists users).

## Admin API credentials

`/api/admin/**` accepts either credential:

- a clinic JWT — path `clinicId` must equal the token's clinic
  (else 404), `/users` requires ADMIN, DOCTOR is read-only; staff
  audit actor is taken from the token, ignoring `X-Admin-Actor`;
- the pilot `X-Admin-Api-Key` (fails closed when `ADMIN_API_KEY` is
  unset) — bootstrap/ops only; retire it once every clinic is on
  portal logins.

`/webhook` (Meta signature-verified) and health endpoints stay public;
every other `/api/**` requires a clinic JWT.

## Configuration

| Env var | Default | Meaning |
|---|---|---|
| `AUTH_JWT_SECRET` | *(unset)* | HS256 signing secret, ≥ 32 chars. **Required in production**; unset = ephemeral per-boot key, restarts log the portal out |
| `AUTH_ACCESS_TOKEN_TTL_SECONDS` | `900` | Access-token lifetime |
| `AUTH_REFRESH_TOKEN_TTL_SECONDS` | `1209600` | Refresh-token lifetime (14 d) |
| `AUTH_PASSWORD_RESET_TTL_SECONDS` | `1800` | Reset-token lifetime |
| `AUTH_MAX_FAILED_LOGIN_ATTEMPTS` | `5` | Failures before lockout |
| `AUTH_LOCKOUT_SECONDS` | `900` | Lockout duration |
| `AUTH_LOGIN_RATE_LIMIT_PER_WINDOW` / `_WINDOW_SECONDS` | `20` / `300` | Per-IP login attempts per window (in-memory; move to edge/shared store when multi-instance) |
| `AUTH_CORS_ALLOWED_ORIGINS` | frontend + localhost dev | Comma-separated CORS origins for `/api/**` |
| `AUTH_PASSWORD_RESET_BASE_URL` | *(unset)* | Frontend origin for reset links |
| `AUTH_BOOTSTRAP_*` | *(unset)* | First-ADMIN seed (above) |

## Audit

`t_clinic_auth_audit` records login success/failure, lockout, logout,
refresh rotation/rejection, password-reset request/completion, user
creation, role changes and deactivation — ids and event types only,
never passwords, tokens, or attempted login identifiers.
