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
- [Data Model (planned)](#data-model-planned)
- [Conversation Flow (planned)](#conversation-flow-planned)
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
| `GET /webhook` verification (`hub.mode`, `hub.verify_token`, `hub.challenge`) | Done |
| `POST /webhook` endpoint | Done |
| Signature verification (`X-Hub-Signature-256`) via filter and interceptor with cached request body | Done |
| Raw payload logging to DB with parse status | Done |
| Payload DTOs and extractor | In progress |
| Dedup by message id | Planned |
| Outgoing `WhatsAppService` (text, list, buttons, template) | Planned |
| Conversation state machine | Planned |
| Doctors, slots, appointments schema | Planned |
| Google Sheet → DB doctor sync | Planned |
| Reminder scheduler | Planned |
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

```yaml
# application.yml
wa:
  verify-token: ${WA_VERIFY_TOKEN}
  app-secret: ${WA_APP_SECRET}
  access-token: ${WA_ACCESS_TOKEN}
  phone-number-id: ${WA_PHONE_NUMBER_ID}
```

Environment variables are read at **startup**. Restart the app after changing any of them.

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
- **Tolerant reader:** DTOs ignore unknown fields (`@JsonIgnoreProperties(ignoreUnknown = true)`), and every field is treated as optional. Unknown message types fall back to a polite default reply.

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

## Data Model (planned)

Every table carries `clinic_id` from day one, so multi-tenancy later is configuration, not a migration.

| Table | Purpose |
|---|---|
| `clinics` | Clinic profile, WhatsApp `phone_number_id`, settings |
| `doctors` | Name, department, days, timings, slot duration, fees |
| `slots` | Bookable time slots per doctor |
| `patients` | Patient identity (phone) and consent |
| `appointments` | Booking records, `UNIQUE(clinic_id, doctor_id, slot_time)` to prevent double booking |
| `conversations` | Per-patient state (`state`, `context` JSON, `updated_at`) |
| `webhook_events` | Raw payloads, `received_at`, `processed`, `error` |

---

## Conversation Flow (planned)

A deterministic **state machine** drives booking. Options come from the DB and the patient taps buttons or lists. An LLM is limited to free-text understanding and FAQ.

| State | Bot sends | Patient input | Next state |
|---|---|---|---|
| `MAIN_MENU` | Book / My appointments / Reception | `book` | `CHOOSE_DOCTOR` |
| `CHOOSE_DOCTOR` | List of doctors | `doc_<id>` | `CHOOSE_DATE` |
| `CHOOSE_DATE` | Today / Tomorrow / Other | `today` etc. | `CHOOSE_SLOT` |
| `CHOOSE_SLOT` | List of free slots | `slot_<ts>` | `CONFIRM` |
| `CONFIRM` | Summary + Confirm / Change | `confirm` | `DONE` |
| any | | "menu" / "cancel" | `MAIN_MENU` |

Rules: every step has a way back to the menu, a state timeout, handling for stale buttons, and a fallback menu when input is not understood. Emergency keywords go straight to "call the clinic or emergency services".

**WhatsApp limits to design around:** a list holds at most 10 rows in total, reply buttons at most 3, and button titles are limited to 20 characters. Use the `id` of a tapped option for logic, not its title.

---

## Roadmap

1. Webhook verification, signature check, raw log *(done)*
2. DTOs and extractor, dedup by message id
3. `WhatsAppService`: text → list → buttons → template
4. Schema (Flyway) and the Google Form / Sheet → DB doctor sync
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