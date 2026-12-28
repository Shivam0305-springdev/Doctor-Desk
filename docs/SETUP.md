# DoctorDesk Setup Notes

DoctorDesk is a Spring Boot application that uses direct SQL through `JdbcClient` for the booking flow. The repository includes no JPA entities for the core clinic, booking, session, and message tables because atomic updates, row locks, and JSON context need explicit SQL.

## Requirements

- Java 17
- Maven (the included Maven wrapper is recommended)
- PostgreSQL 15 or later
- Docker and Docker Compose (optional for local PostgreSQL and ngrok)
- A Meta WhatsApp Business application and access token

## Package layout

The application package root is `com.shivam.doctordesk`:

- `whatsapp.inbound` — webhook controller, payload DTOs, async processor
  - `whatsapp.inbound.security` — raw-body caching and signature verification
  - `whatsapp.inbound.audit` — raw callback audit log
- `whatsapp.outbound` — Graph API client and idempotent sender
- `conversation` — state machine, replies, human handoff
- `booking` — seat booking and queue position
- `infrastructure.persistence` — JDBC repositories
- `auth` — clinic login/RBAC (issue #33): JWT + rotating refresh tokens, roles, password reset; see `docs/CLINIC_AUTH.md`
- `config`, `common` — Spring configuration and shared helpers
- `dev` — local-only test sender, active only with the `dev` profile

## Database migrations

Flyway runs schema migrations from `src/main/resources/db/migration`
(consolidated `V1__init_schema.sql` baseline plus ALTER-only scripts;
issue #59). No seed data runs in the default/prod profile.

For local development, the `dev` profile additionally loads rich seed
data from `src/main/resources/db/migration-dev` (demo clinics, patients,
appointments and portal logins — see `docs/DEV_SEED.md`):

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

Before starting a pilot, create the real clinic row with the clinic's
WhatsApp Phone Number ID. Inbound clinics are matched using
`metadata.phone_number_id`.

## Environment configuration

Set the required variables before starting the application:

```bash
export DB_NAME=doctorDesk
export DB_USERNAME=postgres
export DB_PASSWORD='change-me'
export WA_VERIFY_TOKEN='choose-a-random-verification-token'
export WA_APP_SECRET='your-meta-app-secret'
export WA_ACCESS_TOKEN='your-meta-access-token'
export WA_PHONE_NUMBER_ID='your-whatsapp-phone-number-id'
export WA_API_VERSION='v25.0'
```

## Run locally

```bash
./mvnw spring-boot:run
```

To start PostgreSQL with Docker Compose:

```bash
DB_PASSWORD='change-me' docker compose up -d database
```

Postman examples are available in `docs/postman`. The included pre-request script signs requests with `META_APP_SECRET`.

## WhatsApp webhook

The callback endpoint is `POST /webhook`. Meta must also call `GET /webhook` for the verification handshake. Configure the callback URL and verification token in the Meta application dashboard, then subscribe to the `messages` webhook field.

Webhook request handling is:

1. Verify the raw-body HMAC signature.
2. Persist the raw callback bytes.
3. Process valid callbacks asynchronously.
4. Return HTTP 200 after a valid signature.

## Local testing

```bash
./mvnw test
./mvnw verify
curl -i "http://localhost:8080/webhook?hub.mode=subscribe&hub.verify_token=$WA_VERIFY_TOKEN&hub.challenge=12345"
```

## Operational notes

- Dev seed windows are anchored to the first run (reset the dev DB to re-anchor, see `docs/DEV_SEED.md`); for production, define doctor schedule templates through the admin API (issue #32) and windows are generated automatically 14 days ahead (see README).
- The atomic booking update prevents two patients from taking the final seat.
- A session is locked while a patient message is processed.
- Sending occurs after the database transaction commits.
- Receptionist handoff alerts the clinic's configured staff WhatsApp number(s) (issue #25): configure them via `POST /api/admin/clinics/<clinicId>/handoff-contacts` and get the `handoff_receptionist_alert_v1` Utility template approved in Meta (see `docs/WHATSAPP_TEMPLATES.md`), otherwise alerts outside the staff number's 24-hour window fail visibly on the admin handoff-episodes list. There is no dashboard yet; staff acknowledge episodes via the admin API to stop escalation.
- Unrecognised free text and unsupported media are handed off to a human; stale button taps re-prompt.
- Store phone numbers and webhook payloads according to applicable retention and privacy requirements.
