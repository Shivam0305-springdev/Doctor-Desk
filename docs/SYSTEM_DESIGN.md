# Doctor Desk — System Design

Status: Pilot in development (single clinic first, multi-tenant after pilot)
Last updated: 2026-12-25
Scope note: Sections marked **Current** describe what the code does today on `develop`.
Sections marked **Proposed** are design intent / roadmap, not implemented.

## 1. Problem and goals

Indian clinics lose appointments to phone-tag: patients call during clinic hours,
reception is a bottleneck, and reminders are manual. Doctor Desk lets patients book,
view and cancel appointments over WhatsApp — no app install — while the clinic keeps
deterministic control over capacity.

Goals:
- Booking in under a minute via WhatsApp lists/buttons.
- Never overbook: capacity is enforced by the database, not by the bot's optimism.
- Safe failure: anything the bot cannot handle goes to a human, never a guess.
- Multi-tenant ready schema (`clinic_id` everywhere) without multi-tenant complexity yet.

Non-goals (current): payments, medical advice, free-text LLM booking, admin UI.

## 2. Architecture (Current)

```
Patient ──► WhatsApp ──► Meta Cloud API ──► POST /webhook
                                                │
                              WebhookBodyCachingFilter (cache raw bytes)
                                                │
                              IncomingMessageInterceptor
                              (HMAC-SHA256 X-Hub-Signature-256, constant-time)
                                                │
                              WebhookController: store raw payload
                              (t_incoming_payload_log), return 200 fast
                                                │
                              WebhookProcessor @Async("webhookExecutor")
                                parse → resolve clinic by phone_number_id
                                → ConversationService (state machine)
                                → BookingService / repositories
                                → OutboundMessenger → WhatsAppClient
                                  (Graph API POST /{phone-number-id}/messages)
Patient ◄── WhatsApp ◄── Meta ◄────────────────┘
Status callbacks (sent/delivered/read/failed) update t_outbound_messages.
```

Packages (`com.shivam.doctordesk`):
- `whatsapp.inbound` — WebhookController, WebhookPayload DTOs, InboundMessage
  normalization, WebhookProcessor; `security/` body-caching filter + signature
  interceptor; `audit/` raw payload log.
- `conversation` — ConversationService state machine, State, SessionContext,
  Replies (copy), DateInput (typed dates incl. "kal"), HandoffNotifier.
- `booking` — BookingService with sealed Result (Booked | Full | AlreadyBooked).
- `infrastructure.persistence` — JDBC repositories (Clinic, Booking, Session,
  MessageLog). JPA is present for the audit entity; core paths use JDBC.
- `whatsapp.outbound` — MessageFactory (text/list/buttons), OutboundMessenger
  (idempotent send), WhatsAppClient (RestClient, 5s connect / 10s read timeout).
- `dev` — local-only test sender, `dev` profile only.

Key request-path decisions:
1. **Verify, store raw, ack fast, process async.** Signature failure → 403, nothing
   stored. Valid signature → raw payload persisted, 200 returned, processing on a
   bounded executor (CallerRunsPolicy so events are never silently dropped).
   Parse/process errors are recorded, not returned to Meta (avoids retry storms).
2. **Tolerant reader.** DTOs ignore unknown fields; unknown message types route to
   HUMAN_HANDOFF instead of crashing.
3. **Direct Meta Cloud API, no BSP.** No platform markup; signature checks,
   idempotency, retries and delivery tracking are owned in-house.

## 3. Conversation design (Current)

Deterministic state machine, DB-backed session per (clinic, patient phone):
`IDLE → AWAITING_DOCTOR → AWAITING_DATE → AWAITING_WINDOW → AWAITING_CONFIRM →
BOOKED_EXPECTED`, plus `HUMAN_HANDOFF`.

- Doctor step skipped when the clinic has one doctor.
- Date: list of today + 6 days, or typed text ("25/12", "25 Dec", "kal") parsed by
  DateInput; unreadable dates re-prompt instead of handing off.
- Global commands in every state: menu words, reception, my appointments,
  cancel (`cancelyes_<id>`), emergency keywords → "call emergency services" reply.
- Unrecognised free text / unsupported media → HUMAN_HANDOFF; bot stays silent
  until "menu" or 12-hour handoff timeout. Booking flow resets after 30 min idle.
- Handoff entry (and emergency keywords) opens exactly one episode
  (`t_handoff_episodes`, V12) and alerts configured staff number(s) via
  `t_handoff_notifications` + the idempotent outbound path (free-form text
  inside the staff 24h window, approved Utility template outside it);
  unacknowledged episodes escalate after the per-clinic delay (default
  15 min), acknowledgement/closing stops escalation, failures are
  recorded and visible via the admin handoff API (issue #25).
- Staff operate the handoff via the queue API (issue #26): queue of
  `HUMAN_HANDOFF` sessions oldest-first, takeover (acknowledges the
  episode), staff reply from the clinic number through the idempotent
  outbound path (free-form inside the patient's 24h window, approved
  template outside it), and return-to-bot (session `IDLE`, episode
  closed, patient notified, booking resumes). Every takeover/reply/
  return is audited with actor + timestamp (`t_handoff_staff_actions`,
  V13). Staff actions take the same session-row lock as patient
  messages and the return transition is version/state-conditional, so
  a return racing a patient message neither loses it nor double-replies.
  Pilot auth is the shared admin key plus a self-asserted
  `X-Admin-Actor`; proper per-user clinic auth (#33) must bind the
  actor before multi-tenant use.
- Stale/invalid button taps re-prompt the current step (ids, not titles, drive logic).
- WhatsApp limits respected: ≤10 list rows, ≤3 buttons, ≤20-char button titles.

## 4. Booking and concurrency (Current)

Capacity is window-based (e.g. 10:00–11:00 holds 4), not fixed per-patient slots.
Queue position + expected time are derived from window length / capacity.

- `BookingRepository.takeSeat` is a single atomic UPDATE:
  `booked_count = booked_count + 1 ... WHERE booked_count < capacity RETURNING ...`
  — capacity check and increment cannot race; DB CHECK constraint
  `booked_count <= capacity` is the backstop.
- Duplicate guard: one active appointment per patient/doctor/date
  (`hasActiveAppointment` → AlreadyBooked). Note: this check-then-book is not itself
  atomic; see Proposed for a unique partial index.
- Cancel returns the seat (`GREATEST(booked_count - 1, 0)`) in the same flow.
- BookingService is @Transactional; window/doctor mismatch is treated as Full.

## 5. Idempotency and delivery (Current)

- Inbound: `t_inbound_messages.wamid` UNIQUE + `ON CONFLICT DO NOTHING`;
  ConversationService returns early on duplicate delivery.
- Outbound: PENDING row first with idempotency key (`<inbound wamid>:<index>`,
  unique per clinic) → Graph API call → SENT with Meta wamid, or FAILED with
  error code/message. Replays skip already-existing keys.
- Delivery status callbacks update the outbound row (SENT/DELIVERED/READ/FAILED).

## 6. Data model (Current)

PostgreSQL, Flyway migrations V1–V4, UUID PKs, `clinic_id` on clinic-scoped tables:
- `t_clinic_master` (wa_phone_number_id UNIQUE, timezone, slot duration)
- `t_doctor_master`, `t_patient_master` (UNIQUE clinic+phone, opted_out flag)
- `t_slot_windows` (capacity/booked_count, version, UNIQUE clinic+doctor+date+code)
- `t_appointment_master` (queue_position, expected_time_note, status lifecycle:
  BOOKED_EXPECTED / OVERFLOW_REVIEW / CONFIRMED / CANCELLED / COMPLETED / NO_SHOW)
- `t_chat_sessions` (state + context_json JSONB, last_inbound_at for 24h window)
- `t_incoming_payload_log` (raw audit), `t_inbound_messages`, `t_outbound_messages`

## 7. Security and privacy (Current)

- HMAC-SHA256 webhook signature over raw body, constant-time compare; rejection
  reasons logged, secrets/signatures never logged; phone numbers masked in logs.
- Secrets only via environment variables; dev test sender gated behind `dev` profile.
- Emergency keywords short-circuit to emergency-services guidance; bot gives no
  medical advice.
- DPDP/consent/retention noted in README as pilot requirements.

## 8. Testing and CI (Current)

- 122 unit tests across 17 test classes (state machine, booking, webhook
  parse/process/security, outbound with stubbed Graph API, date parsing).
- JaCoCo gate in `mvn verify`: 70% line / 80% branch. GitHub Actions runs
  `mvn verify` + package on push/PR to `develop`; Dependabot weekly for Maven.
- Known gap: JDBC repositories and dev scaffold are not unit-tested; no
  Testcontainers integration tests yet.

## 9. Proposed / roadmap (not implemented)

1. **Doctor unavailability workflow** (issues #13–#24): schema +
   `RESCHEDULE_REQUIRED` status, atomic preview (deactivate windows, mark
   appointments, never silently cancel), admin API with staff confirmation before
   any patient notification, Utility template notices with reschedule/cancel
   buttons, queued + rate-limited dispatch, atomic reschedule, non-responder
   follow-up list, audit trail, integration tests for concurrency/idempotency.
2. **Reminder scheduler** + daily slot-window generator (respecting unavailability);
   templates for messages outside the 24-hour customer-service window.
3. **AI service (separate Python + LangChain service, decided 2026-12-25):**
   intent/entity extraction and FAQ only — explicitly *not* Spring AI inside
   this service. The Spring Boot service remains the system of record
   (webhook, state machine, capacity, all DB writes); the Python service
   (FastAPI suggested) is stateless, holds no DB or WhatsApp credentials,
   and is called from `ConversationService.toHuman` over authenticated
   internal HTTP (`POST /v1/classify`) with a short timeout and circuit
   breaker. Request carries only the patient message plus minimal clinic
   context (no phone/name/history); response is schema-validated
   structured output: `intent`, `entities`, `confidence`, `faq_answer`,
   `needs_handoff`. Hard rule: the LLM never books — extracted entities
   re-enter the deterministic state machine and the patient always
   confirms; availability and writes stay in `BookingService`. Low
   confidence, `UNKNOWN`, timeout, 5xx, or malformed response → existing
   human handoff, so AI failure degrades to today's behaviour. Per-clinic
   feature flag (off by default) gates the call. Add an eval harness
   (golden conversations, intent accuracy, handoff rate) before launch;
   send no unnecessary PII to the provider. Deployed as its own
   container/process with independent scaling and release cadence.
4. **Outbound resilience:** retry with backoff on transient Graph API failures
   (429/5xx) using the existing idempotency keys; dead-letter visibility for FAILED.
5. **Hardening:** unique partial index for one active appointment per
   patient/doctor/date; session-row locking or version check for concurrent
   messages from the same patient (done for the staff-action race,
   issue #26; patient messages already serialise on the session lock); Actuator + metrics/tracing (booking funnel,
   handoff rate, send failures); raw-payload retention job; consent capture.
6. **Multi-tenancy:** Embedded Signup onboarding, per-clinic tokens, admin platform
   for doctor/schedule data (Google Sheet sync as interim input only; DB stays
   source of truth).

## 10. Trade-offs

- Window+queue model over fixed slots: matches how Indian clinics actually run
  (walk-in queues), at the cost of precise appointment times — mitigated by the
  expected-time note.
- Deterministic flow over LLM-first: predictable, auditable, safe for healthcare;
  free-text flexibility is added later behind the same guardrails.
- Separate Python/LangChain AI service over in-process Spring AI: keeps the
  booking service deterministic and independently deployable, lets the AI
  layer use the Python LLM ecosystem and scale/release on its own cadence,
  and makes the trust boundary explicit (AI service has no DB/WhatsApp
  credentials) — at the cost of a network hop, a versioned HTTP contract,
  and one more service to operate.
- JDBC over JPA for core paths: explicit SQL for atomic seat locking and
  ON CONFLICT idempotency; JPA retained only where it is simpler (audit log).
