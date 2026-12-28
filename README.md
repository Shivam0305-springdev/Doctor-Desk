# DoctorDesk — WhatsApp Appointment Bot for Clinics

A Spring Boot backend that connects clinics to their patients over the **WhatsApp Business Cloud API (Meta)**.
Patients book appointments, get reminders and ask FAQs on WhatsApp. No app install is needed.

> **Status:** Pilot in development. Single clinic first, multi-tenant platform after the pilot works.

---

## Table of Contents

- [Features](#features)
- [How It Works](#how-it-works)
- [Tech Stack](#tech-stack)
- [Project Status](#project-status)
- [Getting Started](#getting-started)
- [Configuration](#configuration)
- [Webhook Security](#webhook-security)
- [Testing Locally](#testing-locally)
- [Data Model](#data-model)
- [Conversation Flow](#conversation-flow)
- [Roadmap](#roadmap)
- [Design Decisions](#design-decisions)
- [Compliance and Privacy](#compliance-and-privacy)

---

## Features

**MVP (pilot)**
- Appointment booking: doctor → date → slot → confirm, using WhatsApp lists and buttons
- Reminders and confirmations via approved **Utility** templates
- Clinic FAQ (timings, fees, location)
- Reschedule and cancel
- Handoff to the receptionist when the bot cannot help

**Later**
- Free-text understanding with an LLM (intent and entity extraction, FAQ)
- Admin platform for doctor data and new clinic onboarding
- Multi-tenant support (many clinics, one backend)

---

## How It Works

```
Patient ──► WhatsApp ──► Meta Cloud API ──► POST /webhook (this app)
                                                │
                                   verify signature (HMAC-SHA256)
                                                │
                                   store raw payload ──► DB (webhook_events)
                                                │
                                      parse ──► conversation state machine
                                                │
                              Cloud API (messages) ◄── reply (text / list / buttons / template)
Patient ◄── WhatsApp ◄── Meta ◄──────────────────┘
```

- **Incoming:** Meta calls this app's `/webhook` (callback). The app never polls.
- **Outgoing:** The app calls `POST /{phone-number-id}/messages` on the Graph API with a bearer token.
- Interactive messages (lists and buttons) can only be sent within **24 hours** of the patient's last message. Reminders outside that window use approved **templates**.

---

## Tech Stack

| Area | Choice |
|---|---|
| Language / Framework | Java 17, Spring Boot 4 |
| HTTP client | Spring `RestClient` |
| Database | PostgreSQL, Flyway migrations |
| Messaging | WhatsApp Business Cloud API (Meta, direct, no BSP) |
| Local tunnelling | ngrok |
| Doctor data (pilot) | Google Form → Google Sheet → synced into DB |
| AI (planned) | Spring AI, for FAQ and intent extraction only |

---

## Project Status

| Component | Status |
|---|---|
| `GET /webhook` verification (`hub.mode`, `hub.verify_token`, `hub.challenge`) | Implemented |
| `POST /webhook` endpoint | Implemented |
| Signature verification (`X-Hub-Signature-256`) with a cached raw body | Implemented |
| Raw payload audit logging | Implemented |
| Payload DTOs and inbound normalization | Implemented |
| Duplicate inbound message deduplication | Implemented |
| Outgoing text and interactive messages | Implemented |
| Outgoing Utility template messages (`doctor_unavailable_reschedule_v1`) | Implemented in code; Meta template approval pending (see `docs/WHATSAPP_TEMPLATES.md`) |
| Unavailability notification outbox (queued, rate-limited dispatch) | Implemented (issue #16) |
| Conversation state machine | Implemented |
| Doctors, slots, and appointments schema | Implemented |
| Booking, cancellation, and atomic seat locking | Implemented |
| Session timeout and receptionist handoff | Implemented |
| Receptionist handoff notification (staff WhatsApp alert + escalation) | Implemented in code (issue #25); Meta template approval + staff-contact config pending (see `docs/WHATSAPP_TEMPLATES.md`) |
| Staff takeover, reply and return-to-bot (handoff queue API) | Implemented in code (issue #26); staff-reply template approval pending for replies outside the 24-hour window |
| Daily slot-window generator | Implemented (issue #32: schedule templates + holidays, hourly sweep + startup backfill) |
| Clinic portal doctor schedule & slot API | Implemented (issue #35: doctor CRUD, weekly schedule with consultMins capacity derivation, impact preview, slot capacity/close overrides; see `docs/PORTAL_SCHEDULE.md`) |
| Clinic portal patient directory & clinic settings API | Implemented (issue #38: patient search/history, staff edits, duplicate merge, clinic profile/FAQ with ETag-versioned AI context, STOP opt-out honoured in all outbound flows, DPDP-audited CSV export; see `docs/PORTAL_PATIENTS_CLINIC.md`) |
| Dev seed data | Implemented (issue #59: consolidated V1 Flyway baseline, rich repeatable seed under the `dev` profile only; see `docs/DEV_SEED.md`) |
| Reminder scheduler | Planned |
| Google Sheet → DB doctor sync | Planned |
| Multi-tenant and onboarding | Post-pilot |

---

## Getting Started

### Prerequisites

- Java 17, Maven
- PostgreSQL (Docker Compose recommended)
- ngrok account
- A Meta app with the **"Connect with customers through WhatsApp"** use case, a WhatsApp Business Account and a phone number (the Meta test number works for development)

### Meta setup (one time)

1. Create a Meta app on [developers.facebook.com](https://developers.facebook.com) with the WhatsApp use case.
2. From the use case's **Customize** screens, note down the **Phone number ID**, **WABA ID** and a **temporary access token**.
3. Add your personal number as a verified recipient and send the `hello_world` template to confirm the number works.
4. Copy the **App Secret** from **App settings → Basic**.
5. Choose your own **verify token** (any random string).

### Run

```bash
# 1. Set environment variables (see Configuration)
export WA_VERIFY_TOKEN=...
export WA_APP_SECRET=...
export WA_ACCESS_TOKEN=...
export WA_PHONE_NUMBER_ID=...
export WA_WABA_ID=...

# 2. Start the app
./mvnw spring-boot:run

# 3. Expose it
ngrok http 8080
```

### Connect the webhook to Meta

1. In the Meta dashboard, open the WhatsApp use case **Configuration**.
2. Set **Callback URL** to `https://<your-ngrok-domain>/webhook` and set the **Verify token** to your `WA_VERIFY_TOKEN`.
3. Click **Verify and save**.
4. **Subscribe to the `messages` field.** Verification can pass while messages still do not arrive if this is skipped.
5. Send "Hi" from your verified personal number to the test number.

> Free ngrok URLs change on restart. Update the callback URL in Meta each time, or claim a static ngrok domain.

---

## Project Structure

```text
src/main/java/com/shivam/doctordesk/
├── DoctorDeskApplication.java
├── common/                      Shared JSON, phone, and formatting helpers
├── config/                      Async executor and MVC interceptor registration
├── whatsapp/
│   ├── inbound/                 Webhook controller, payload DTOs, normalization, async processor
│   │   ├── security/            Raw-body caching filter and X-Hub-Signature-256 verification
│   │   └── audit/               Raw callback audit log (JPA entity + repository)
│   └── outbound/                Graph API client, message builders, idempotent sender
├── conversation/                State machine, session context, reply copy, human handoff
├── handoff/                     Staff takeover, reply and return-to-bot (issue #26)
├── notification/                Outbox dispatch, reminders, handoff alerts
├── admin/                       Pilot admin API (API-key protected)
├── booking/                     Seat booking and queue-position logic
├── infrastructure/
│   └── persistence/             JDBC repositories (clinic, booking, session, message log)
└── dev/                         Local-only test sender (loaded with the `dev` profile)
```

Request path: `whatsapp.inbound` → `conversation` → `booking` / `infrastructure.persistence` → `whatsapp.outbound`.

Core database schema is managed by Flyway in `src/main/resources/db/migration`.

### Dev profile

`GET /send` (in `dev/`) sends a fixed test message through the Graph API. It is only registered when the `dev` profile is active. The `dev` profile also loads rich seed data (2 clinics, 88 patients, 165 appointments) from `db/migration-dev`; the default/prod profile gets schema only, no seed (issue #59, see `docs/DEV_SEED.md`):

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

---

## Configuration

All secrets come from environment variables. Never commit them.

| Variable | Purpose |
|---|---|
| `WA_VERIFY_TOKEN` | Your own string, checked during the `GET /webhook` handshake |
| `WA_APP_SECRET` | Used to compute the HMAC-SHA256 of incoming webhooks |
| `WA_ACCESS_TOKEN` | Bearer token for outgoing Cloud API calls (a temporary token expires in 24h; use a System User token for production) |
| `WA_PHONE_NUMBER_ID` | Used in the messages API URL (this is not the phone number itself) |
| `WA_WABA_ID` | WhatsApp Business Account ID |
| `DB_NAME` | PostgreSQL database name (default: `doctorDesk`) |
| `DB_USERNAME` | PostgreSQL username (default: `postgres`) |
| `DB_PASSWORD` | PostgreSQL password (required) |
| `ADMIN_API_KEY` | Shared key for the pilot admin API (`X-Admin-Api-Key` header); when unset the admin endpoints reject every request |
| `WA_TEMPLATE_DOCTOR_UNAVAILABLE_NAME` | Approved doctor-unavailability Utility template name (default: `doctor_unavailable_reschedule_v1`) |
| `WA_TEMPLATE_DOCTOR_UNAVAILABLE_LANGUAGE` | Approved template language code (default: `en`) |
| `NOTIFICATION_DISPATCH_ENABLED` | Drain the notification outbox (default: `true`; `false` pauses sending, notices stay queued) |
| `NOTIFICATION_DISPATCH_BATCH_SIZE` | Max notices claimed per dispatch poll (default: `20`) |
| `NOTIFICATION_DISPATCH_SENDS_PER_SECOND` | Dispatch send-rate limit (default: `5`) |
| `NOTIFICATION_DISPATCH_MAX_ATTEMPTS` | Send attempts before a notice is `FAILED` for manual follow-up (default: `5`) |
| `NOTIFICATION_REMINDER_ENABLED` | Schedule the one non-responder reminder (default: `true`; `false` pauses scheduling, the follow-up list keeps working) |
| `NOTIFICATION_REMINDER_DELAY_SECONDS` | Delay after the initial notice is delivered before the one reminder (default: `10800`, 3 hours) |
| `NOTIFICATION_REMINDER_BATCH_SIZE` | Max reminders enqueued per reminder scan (default: `100`) |
| `SLOT_GENERATION_ENABLED` | Scheduled slot-window generation sweep + startup backfill (default: `true`; `false` pauses them, admin template edits and the manual-run endpoint still generate) |
| `SLOT_GENERATION_HORIZON_DAYS` | Days ahead of the clinic-local today to generate windows for (default: `14`) |

```yaml
# application.yaml
wa:
  verify-token: ${WA_VERIFY_TOKEN}
  app-secret: ${WA_APP_SECRET}
  api-version: ${WA_API_VERSION:v25.0}
  business_phn_no_id: ${WA_PHONE_NUMBER_ID}

whatsapp:
  api:
    access-token: ${WA_ACCESS_TOKEN}
    base-url: ${WA_GRAPH_API_BASE_URL:https://graph.facebook.com/v25.0}
  templates:
    doctor-unavailable:
      name: ${WA_TEMPLATE_DOCTOR_UNAVAILABLE_NAME:doctor_unavailable_reschedule_v1}
      language: ${WA_TEMPLATE_DOCTOR_UNAVAILABLE_LANGUAGE:en}
```

Environment variables are read at **startup**. Restart the app after changing any of them.

### Admin API: doctor unavailability (pilot)

Clinic staff mark a doctor unavailable through the admin API. Every request
needs the `X-Admin-Api-Key` header (optional `X-Admin-Actor` is recorded as
`created_by`). Creating/previewing sends **no** patient message; it blocks
the affected slot windows, marks eligible appointments
`RESCHEDULE_REQUIRED`, and returns how many patients are affected. Staff then
explicitly confirm. Confirmation enqueues one notification per affected
patient into the outbox (`t_notification_outbox`, idempotency key
`unavail:<unavailabilityId>:<appointmentId>`) and only then marks the record
`NOTIFIED` — same transaction, so notices cannot be lost. A background
dispatcher drains the queue in rate-limited batches (default 20 per poll,
5 sends/second) with backoff retries; failed/undeliverable notices stay
`FAILED` in the outbox for manual follow-up. Confirmation is idempotent, so
repeating it enqueues nothing twice.

```bash
# 1. Create a draft + preview impact (201). Omit fromTime/toTime for a full day.
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/doctor-unavailability" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "X-Admin-Actor: receptionist-1" \
  -H "Content-Type: application/json" \
  -d '{"doctorId":"<doctorId>","unavailableDate":"2026-12-28","kind":"LEAVE","reasonInternal":"family function"}'
# -> {"id":"...","status":"DRAFT","affectedPatientCount":2,...}

# 2. Re-preview a draft if needed
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/doctor-unavailability/<id>/preview" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"

# 3. Explicitly confirm (safe to retry; repeats return "alreadyConfirmed": true)
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/doctor-unavailability/<id>/confirm" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
# -> {"status":"NOTIFIED","confirmed":true,"alreadyConfirmed":false,"affectedPatientCount":2,"enqueuedNotificationCount":2,"newlyEnqueuedCount":2,...}
```

Errors are RFC 9457 `application/problem+json`: `400` invalid date/time
range or body, `401` missing/wrong API key, `404` unknown clinic, doctor not
in the clinic, or unknown unavailability id, `409` wrong state for the action
(e.g. previewing after confirmation). Delivery outcomes are queryable per
unavailability — `GET .../doctor-unavailability/<id>/notifications`, or
`?status=FAILED` for only the notices staff must follow up manually (each
row carries its `kind` — `INITIAL` or `REMINDER` — attempts and the last
error). The template the dispatcher sends is implemented (issue #23, below).

### Non-responders, one reminder, and the receptionist follow-up list

A patient who has not rescheduled or cancelled within
`NOTIFICATION_REMINDER_DELAY_SECONDS` (default 3 hours) of the initial
notice being delivered gets **exactly one reminder** — the same template
and buttons, enqueued in the same outbox under its own idempotency key
(`unavail-reminder:<unavailabilityId>:<appointmentId>`), so retried
scheduling or dispatch can never duplicate it and it is not deduplicated
against the first notice. A notice whose patient already decided before
dispatch is recorded `SKIPPED` and never sent. Nothing is ever
auto-cancelled: with no response after the reminder the appointment stays
booked as `RESCHEDULE_REQUIRED` (pending the patient's decision).

Receptionists get the manual-contact list from the admin API:

```bash
curl "localhost:8080/api/admin/clinics/<clinicId>/notification-follow-ups" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
# optional: ?reason=FAILED_DELIVERY | ?reason=NON_RESPONDER, &limit=50 (default 100, max 500)
```

Each row is a still-undecided appointment that either could not be reached
(`FAILED_DELIVERY` — initial notice or reminder terminally failed,
including opted-out patients) or has not responded within the reminder
delay (`NON_RESPONDER`), with patient name/phone, doctor, appointment
date/window and the delivery context (status, attempts, sent-at, last
error) of both notices. A patient who reschedules or cancels drops off
the list immediately.

### WhatsApp Utility template: doctor unavailable

Patients whose appointment is affected by a doctor unavailability are
notified with the approved Utility template `doctor_unavailable_reschedule_v1`
(language `en`), because that message usually falls outside the 24-hour
customer-service window. Its body carries only the clinic name, doctor name,
appointment date and time window — never the internal unavailability reason,
and no promotional content. Two quick-reply buttons, **Reschedule** and
**Cancel appointment**, return per-appointment payloads
(`resched_<appointmentId>` / `cancelyes_<appointmentId>`) on the webhook.

The template must be created and **approved in Meta WhatsApp Manager**
before any send can succeed; the exact category, body text, sample values
and button order to create are documented in
[`docs/WHATSAPP_TEMPLATES.md`](docs/WHATSAPP_TEMPLATES.md). Sends go through
the same idempotent outbound path as other messages (`TEMPLATE` rows in
`t_outbound_messages`), driven by the notification outbox of issue #16:
confirmation enqueues, the rate-limited dispatcher sends, and a retried
confirmation or dispatch can never message a patient twice.

Tapping **Cancel appointment** (`cancelyes_<appointmentId>`) cancels that
patient's affected (`RESCHEDULE_REQUIRED`) appointment and returns its seat
exactly once — the same handler as cancelling from *My appointments*, and it
works even while the chat is in human handoff. Duplicate or stale taps
(already cancelled, completed, no-show) change nothing and get a clear
"no longer active" reply with the main menu instead of silence.

Tapping **Reschedule** (`resched_<appointmentId>`, issue #17) enters the
normal booking flow with the affected appointment's doctor preselected and,
where another active doctor shares the specialization, a *Change doctor*
option for those alternatives (if the original doctor is no longer active,
the alternatives are offered instead). It also works during human handoff.
The original appointment is never touched while choosing: on confirm, the
replacement seat is taken first and only then is the original cancelled and
its seat returned, all in one transaction — so if the replacement window is
full/unavailable, the patient already has an appointment that day, or the
booking fails, the original appointment and seat remain unchanged and the
patient is told so and can choose again. On success the patient gets the new
appointment details with confirmation that the previous appointment was
cancelled. Stale or duplicate taps (already rescheduled/cancelled,
completed, no-show, another patient's appointment) change nothing and get a
clear "can no longer be rescheduled" reply with the main menu.


### Receptionist handoff notification (issue #25)

Entering `HUMAN_HANDOFF` — unrecognised free text, unsupported media, or
the reception command — and emergency keywords now alert the clinic's
staff WhatsApp number(s) in real time instead of only logging. Exactly
one handoff episode is opened per entry (`t_handoff_episodes`, migration
V12): repeat patient messages during handoff stay silent and never
re-notify, and leaving handoff (menu, cancel/reschedule tap, 12-hour
timeout) closes the episode. The alert carries clinic, patient name and
full phone (full only in the staff message; logs mask both numbers),
reason, last message summary, clinic-local timestamp, and any active
appointment. A staff number inside Meta's 24-hour customer-service
window gets free-form text; outside it (the normal case) the approved
Utility template `handoff_receptionist_alert_v1` is used — it must be
created and **approved in Meta** before alerts can land, see
[`docs/WHATSAPP_TEMPLATES.md`](docs/WHATSAPP_TEMPLATES.md). Sends go
through the same idempotent outbound path as patient messages, dispatch
immediately after the conversation transaction commits (a send failure
never breaks the patient flow), retry with backoff, and record terminal
failures — including a clinic with no staff contact configured
(`NO_STAFF_CONTACT`) — on the notification row instead of failing
silently. Unacknowledged episodes re-notify (escalate) after the clinic's
configured delay, pilot default 15 minutes, until staff acknowledge.

Staff contacts, the escalation delay, and episodes are managed through
the admin API (same `X-Admin-Api-Key` header):

```bash
# Configure the staff number(s) that receive handoff alerts
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/handoff-contacts" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "Content-Type: application/json" \
  -d '{"label":"Reception desk","phone":"+9198XXXXXXXX"}'
curl "localhost:8080/api/admin/clinics/<clinicId>/handoff-contacts?activeOnly=true" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
# DELETE .../handoff-contacts/<contactId> deactivates a number

# Per-clinic escalation delay (default 15 minutes)
curl -X PUT "localhost:8080/api/admin/clinics/<clinicId>/handoff-settings" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "Content-Type: application/json" \
  -d '{"escalationMinutes":15}'

# Open episodes with per-alert delivery status; acknowledge stops escalation
curl "localhost:8080/api/admin/clinics/<clinicId>/handoff-episodes?status=OPEN" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/handoff-episodes/<episodeId>/acknowledge" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "X-Admin-Actor: reception-1"
```

### Staff takeover, reply and return-to-bot (issue #26)

Staff operate the handoff through the queue API (same `X-Admin-Api-Key`
header; every staff action also requires `X-Admin-Actor` naming the staff
member for the audit trail — self-asserted under the shared pilot key,
proper per-user clinic auth is issue #33 and is required before
multi-tenant use):

```bash
# Who is waiting, oldest first: patient, reason, waiting since, last
# message, active appointment, 24-hour window state
curl "localhost:8080/api/admin/clinics/<clinicId>/handoff-queue" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"

# Claim the chat (acknowledges the episode, stops escalation)
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/handoff-queue/<sessionId>/takeover" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "X-Admin-Actor: reception-1" \
  -H "Idempotency-Key: <uuid>"

# Reply to the patient from the clinic number (tracked in the outbound log)
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/handoff-queue/<sessionId>/reply" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "X-Admin-Actor: reception-1" \
  -H "Idempotency-Key: <uuid>" -H "Content-Type: application/json" \
  -d '{"text":"Hello, the consultation fee is Rs 500."}'

# Hand back to the bot: session IDLE, patient notified, booking resumes
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/handoff-queue/<sessionId>/return-to-bot" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "X-Admin-Actor: reception-1" \
  -H "Idempotency-Key: <uuid>"

# Takeover / reply / return audit trail for the session
curl "localhost:8080/api/admin/clinics/<clinicId>/handoff-queue/<sessionId>/audit" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
```

Behaviour, defined:

- **Queue** lists only sessions currently in `HUMAN_HANDOFF` for the
  clinic, oldest waiting first, with patient, reason, waiting since,
  last patient message, active appointment (episode snapshot) and
  whether the patient's 24-hour customer-service window is open. A
  legacy handoff session with no live episode is still listed and can
  be replied to / returned.
- **Takeover** acknowledges the live episode (escalation stops, latest
  taker recorded for shift handover). A first staff reply to an
  unacknowledged episode takes over implicitly. Both are audited.
- **Staff reply** goes through the same idempotent outbound path as bot
  messages: free-form text only inside the patient's 24-hour window
  (checked against the inbound log), otherwise the approved Utility
  template `handoff_staff_reply_v1` (see
  [`docs/WHATSAPP_TEMPLATES.md`](docs/WHATSAPP_TEMPLATES.md)). The
  response carries the audit id, delivery status and wamid; a recorded
  `FAILED` delivery can be retried with the same `Idempotency-Key`
  without ever messaging the patient twice.
- **Return-to-bot** sets the session `IDLE` with an empty context,
  closes the episode (`RETURNED_TO_BOT`) and notifies the patient
  ("You're back with the booking assistant — type menu anytime"), so
  booking resumes normally. The state change commits before the notice
  is sent, so booking resumes even if the notice fails (retry it with
  the same `Idempotency-Key` while the patient is still idle). The
  patient-initiated `menu` exit and the 12-hour timeout are unchanged.
- **Audit trail** (`t_handoff_staff_actions`, migration V13): every
  takeover, reply and return records actor + timestamp, the reply text,
  and the delivery outcome; also visible as `staffActions` on the
  episode detail view. No silent state changes.
- **Concurrency:** staff actions lock the session row exactly like the
  conversation flow, and the return transition is version/state
  conditional, so a return racing a patient message neither loses the
  message nor double-replies, and a double return sends one notice.
  Sends happen after the locking transaction commits, so Meta latency
  never holds the session lock.
- Errors are RFC 9457 problem JSON: 400 invalid (including a missing
  `X-Admin-Actor`), 404 unknown clinic/session, 409 session not in
  handoff or an idempotency-key conflict. New actions answer 201,
  idempotent replays 200.

### Admin API: doctor schedule templates, holidays, and slot generation (issue #32)

Bookable windows are generated automatically from recurring schedule
templates (`t_doctor_schedule`, migration V11): one template is one window
of one doctor's week, split shifts are several templates for the same day,
and a weekly off day simply has none. An hourly idempotent sweep plus a
startup backfill generate windows from the clinic-local today through
`SLOT_GENERATION_HORIZON_DAYS` ahead (default 14), so the horizon advances
daily in each clinic's own timezone. Clinic holidays (`t_clinic_holiday`)
and doctor unavailability produce no windows. Every template/holiday change
through this API reconciles immediately in the same transaction and returns
the generation counts (`created`/`updated`/`cancelled`/`skipped*`).

Template-change behaviour, defined: changes apply to **future unbooked
windows only**. An unbooked generated window is updated to the new
capacity/timing, cancelled when its template is removed/deactivated or a
holiday/unavailability covers it, and reactivated if the template returns.
A **booked window is never modified or cancelled** by generation or by
template/holiday edits — move those patients through the unavailability
flow above. Re-running generation creates no duplicates and never resets
`booked_count`. Overlapping active templates for one doctor/day (same window
code or overlapping times with overlapping effective ranges) are rejected;
effective-date the old template to end before its replacement starts to
change capacity/timing from a future date.

```bash
# Create a Mon morning template (201). Repeat per day/window for split shifts;
# omit effectiveTo for open-ended. Windows for the next 14 days appear at once.
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/doctor-schedules" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "Content-Type: application/json" \
  -d '{"doctorId":"<doctorId>","dayOfWeek":"MONDAY","windowCode":"MORNING_10_13",
       "startTime":"10:00","endTime":"13:00","capacity":12,"effectiveFrom":"2026-12-28"}'
# -> {"template":{...},"generation":{"created":3,"updated":0,"cancelled":0,...}}

curl "localhost:8080/api/admin/clinics/<clinicId>/doctor-schedules?doctorId=<doctorId>&activeOnly=true" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
curl -X PUT "localhost:8080/api/admin/clinics/<clinicId>/doctor-schedules/<templateId>" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "Content-Type: application/json" \
  -d '{"dayOfWeek":"MONDAY","windowCode":"MORNING_10_13","startTime":"10:00",
       "endTime":"13:00","capacity":16,"effectiveFrom":"2026-12-28"}'
curl -X DELETE "localhost:8080/api/admin/clinics/<clinicId>/doctor-schedules/<templateId>" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"   # deactivate; unbooked windows cancelled

# Clinic holiday (whole-clinic closure for one clinic-local date)
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/clinic-holidays" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY" -H "Content-Type: application/json" \
  -d '{"holidayDate":"2027-01-01","name":"New Year"}'
curl "localhost:8080/api/admin/clinics/<clinicId>/clinic-holidays" -H "X-Admin-Api-Key: $ADMIN_API_KEY"
curl -X DELETE "localhost:8080/api/admin/clinics/<clinicId>/clinic-holidays/<holidayId>" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"   # windows regenerate

# Force generation/reconciliation for one clinic now (idempotent)
curl -X POST "localhost:8080/api/admin/clinics/<clinicId>/slot-generation/run" \
  -H "X-Admin-Api-Key: $ADMIN_API_KEY"
```

The booking date list (today + 6) only offers dates with at least one
bookable window, and today's windows that have already ended are not
offered.

---

## Webhook Security

Request handling order for `POST /webhook`:

```
raw bytes
  1. verify signature            → fail: 403, nothing stored
  2. store raw payload in DB     → fail: 500 (so Meta retries)
  3. parse + process (try/catch) → fail: record error on the row
  4. update processed / error
  5. return 200                  (always, once the signature is valid)
```

- **Signature:** HMAC-SHA256 of the **raw request body** using the App Secret, compared in constant time against the `sha256=<hex>` value in `X-Hub-Signature-256`.
- **Cached body:** a filter caches the body bytes up front so the interceptor can verify the signature and the controller can still read the body.
- **Always 200 after a valid signature:** non-2xx makes Meta retry, so a bad payload would keep arriving. Parse errors go to the DB, not to Meta.
- **Rejections are logged** with a reason (`MISSING_HEADER`, `BAD_FORMAT`, `MISMATCH`). The secret and full signatures are never logged.
- **Tolerant reader:** DTOs ignore unknown fields (`@JsonIgnoreProperties(ignoreUnknown = true)`), and every field is treated as optional. Unknown message types are handed off to reception (`HUMAN_HANDOFF`).

---

## Automated Tests

```bash
./mvnw clean verify    # unit tests + JaCoCo gate (70% line / 80% branch)
```

Unit tests (`src/test/java`, `*UnitTests`) cover the conversation state machine, booking, webhook parsing/processing, outbound sending (Graph API stubbed with a local HTTP server) and webhook security. Repositories and the Graph API are mocked, so no database or network is needed. The Postgres repositories and the `dev` scaffold are not unit-tested.

---

## Testing Locally

**Verification handshake**

```bash
curl -i "localhost:8080/webhook?hub.mode=subscribe&hub.verify_token=$WA_VERIFY_TOKEN&hub.challenge=999"
# expect: 200 and body 999
# wrong token → 403
```

**Signed POST (simulates Meta)**

```bash
BODY='{"test":"hello"}'
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac "$WA_APP_SECRET" | sed 's/^.* //')
curl -i -X POST localhost:8080/webhook \
  -H "Content-Type: application/json" \
  -H "X-Hub-Signature-256: sha256=$SIG" \
  -d "$BODY"
```

Expected results:

| Case | Result |
|---|---|
| Valid signature | 200, row stored, body reaches the controller |
| Body changed by one character | 403 |
| Header missing | 403 |
| Signature made with the wrong secret | 403 |
| `GET` verification | challenge returned |

**Debugging with ngrok:** open `http://localhost:4040` to see every request (headers, body, response status) and use **Replay** instead of sending a phone message each time.

---

## Data Model

The pilot schema is created by Flyway and uses `clinic_id` on clinic-scoped records.

| Table | Purpose |
|---|---|
| `t_clinic_master` | Clinic profile and WhatsApp `phone_number_id` |
| `t_doctor_master` | Doctor name, specialization, and clinic association |
| `t_patient_master` | Patient identity and clinic association |
| `t_slot_windows` | Bookable time windows and seat capacity (`schedule_template_id` links generated windows to their template) |
| `t_doctor_schedule` | Recurring doctor schedule templates windows are generated from (issue #32) |
| `t_clinic_holiday` | Whole-clinic closure dates; no windows are generated (issue #32) |
| `t_appointment_master` | Appointment records and queue position |
| `t_chat_sessions` | Per-patient state and JSON context |
| `t_incoming_payload_log` | Raw Meta callback audit data |
| `t_inbound_messages` | Normalized inbound message and delivery deduplication |
| `t_outbound_messages` | Outbound message traces and idempotency keys |
| `t_handoff_episodes` / `t_handoff_notifications` | Handoff episodes and staff alerts (issue #25) |
| `t_handoff_staff_actions` | Staff takeover/reply/return audit trail (issue #26) |

---

## Conversation Flow

A deterministic **state machine** (`conversation.ConversationService`) drives booking. Options come from the DB and the patient taps buttons or lists.

| State | Bot sends | Patient input | Next state |
|---|---|---|---|
| `IDLE` | Book / My appointments / Reception | `book` | `AWAITING_DOCTOR` (skipped if only one doctor) |
| `AWAITING_DOCTOR` | List of doctors | `doc_<id>` | `AWAITING_DATE` |
| `AWAITING_DATE` | List: only dates in today + 6 with a bookable window, or type a date (`25/12`, `25 Dec`, `kal`, …) | `date_<yyyy-MM-dd>` or typed text | `AWAITING_WINDOW` |
| `AWAITING_WINDOW` | List of open time windows | `win_<id>` | `AWAITING_CONFIRM` |
| `AWAITING_CONFIRM` | Summary + Confirm / Change | `confirm_yes` | `BOOKED_EXPECTED` |
| any | | "menu", "hi", … | `IDLE` |
| any | | "reception" or **anything outside the template flow** | `HUMAN_HANDOFF` |

Rules:
- Unrecognised free text and unsupported media (image, voice, location, …) are handed to a human (`HUMAN_HANDOFF`) and alert the clinic's staff number(s) exactly once per episode (issue #25; unacknowledged episodes escalate after the clinic's delay, default 15 min). The bot stays silent until staff return the chat to the bot (issue #26), the patient types "menu", or the 12-hour handoff timeout expires. Emergency keywords also alert staff immediately while keeping the conversation state.
- **Exception, date step:** typed text is read as a date (day first; a missing year means the next occurrence). Unreadable text or a date outside today + 6 days re-prompts with the date list instead of handing off. Media and "reception" still hand off.
- Stale or invalid button taps re-prompt the current step.
- Booking steps reset after 30 minutes of inactivity.
- Emergency keywords always get the "call emergency services" reply.
- An LLM fallback is planned for out-of-flow input; it will replace the human handoff at `ConversationService.toHuman`.

**WhatsApp limits to design around:** a list holds at most 10 rows in total, reply buttons at most 3, and button titles are limited to 20 characters. Use the `id` of a tapped option for logic, not its title.

---

## Roadmap

1. Webhook verification, signature check, raw log *(done)*
2. DTOs and extractor, dedup by message id
3. Expand `WhatsAppClient` support for additional templates and delivery-state handling
4. Google Form / Sheet → DB doctor sync
5. State machine and booking flow
6. Reminder scheduler and receptionist handoff
7. Pilot with one clinic (dedicated number, approved templates, business verification)
8. Free-text intent extraction and FAQ with an LLM
9. Admin platform, clinic onboarding (Embedded Signup), multi-tenancy

---

## Design Decisions

- **Direct Meta Cloud API, no BSP:** no markup or monthly platform fee, full control. Signature checks, idempotency, retries and delivery-status tracking are our responsibility.
- **DB as source of truth, Sheets only as input:** doctor data is synced from Google Sheets; appointments live in Postgres where constraints prevent double booking.
- **Store raw first, parse second:** if parsing fails or Meta changes the format, the original payload is still available for replay.
- **LLM is not allowed to book:** the LLM only extracts intent and fields; availability and writes are validated by deterministic code.

---

## Compliance and Privacy

- Patient phone numbers and messages are sensitive data. Take **consent** at the first interaction and follow applicable data protection law (India: DPDP Act).
- Define a **retention period** for raw webhook payloads and limit DB access.
- Do not send unnecessary PII to any LLM provider, and never give medical advice from the bot.
- Keep each clinic's Meta account, number and billing under the clinic's ownership where possible, and agree on number transfer terms in the contract.

---

## License

TBD