# WhatsApp Utility Templates

Template messages are the only way to message a patient outside the 24-hour
customer-service window (for example, telling them their doctor is unavailable
for an appointment booked days ago). A template must be created in Meta
WhatsApp Manager and **approved** before the API can send it; until approval,
sends fail at Meta and the outbound row is marked `FAILED` with Meta's error
code. Creating/approving the template is a manual Meta-console step — no code
in this repo can do it, and no real template send should be attempted until
the template below shows as approved for the clinic's WhatsApp Business
Account (WABA).

## `doctor_unavailable_reschedule_v1` (issue #23)

Create this template in WhatsApp Manager → Message templates → Create
template, with exactly these settings. Name, language, variable count and
button order are a contract with `DoctorUnavailableTemplate`; changing any of
them in Meta without changing the code (or the config below) breaks sends.

| Setting | Value |
|---|---|
| Category | **Utility** (not Marketing — the message is about an existing appointment; promotional content would get it reclassified or rejected) |
| Name | `doctor_unavailable_reschedule_v1` |
| Language | English (`en`) |
| Header | None |
| Footer | None |
| Buttons | 2 quick-reply buttons, in this order: `Reschedule`, then `Cancel appointment` |

Body text (paste exactly; `{{1}}`–`{{4}}` are filled per appointment):

```text
Hello, this is {{1}}. We are sorry, but {{2}} is unavailable for your appointment on {{3}} ({{4}}). Please choose an option below: reschedule to another time, or cancel this appointment.
```

Sample values Meta asks for during creation:

| Variable | Meaning | Sample |
|---|---|---|
| `{{1}}` | Clinic name | `Test Clinic` |
| `{{2}}` | Doctor name | `Dr Rao` |
| `{{3}}` | Appointment date | `28 Dec 2026` |
| `{{4}}` | Appointment time window | `10:00 AM - 11:00 AM` |

Rules baked into the code and this text:

- **No internal reason.** Why the doctor is unavailable (leave, illness,
  family, …) is stored as `reason_internal` and is never a template
  parameter. The patient only learns the doctor is unavailable.
- **No promotional content.** No offers, discounts or marketing copy — that
  keeps the template in the Utility category.
- **Button payloads are per-send, not part of the template.** WhatsApp
  Manager only stores the button labels. At send time the code attaches
  payload `resched_<appointmentId>` to button index 0 (Reschedule) and
  `cancelyes_<appointmentId>` to button index 1 (Cancel appointment); those
  payloads come back on the webhook when the patient taps. If the button
  order in Meta is ever changed, the payloads would land on the wrong labels.

## `handoff_receptionist_alert_v1` (issue #25)

The receptionist handoff alert goes to the clinic's configured staff
WhatsApp number(s). A staff number usually never messages the clinic bot,
so it is normally **outside** the 24-hour customer-service window and only
an approved Utility template can reach it. (If the staff number did
message the clinic within the last 24 hours, the code sends the same
content as free-form text instead; the window is checked against the
inbound log for that exact number, never assumed.) Create this template
in WhatsApp Manager with exactly these settings. Name, language and
variable count/order are a contract with `HandoffAlertTemplate`.

| Setting | Value |
|---|---|
| Category | **Utility** (operational alert to clinic staff about a patient waiting for reception; no promotional content) |
| Name | `handoff_receptionist_alert_v1` |
| Language | English (`en`) |
| Header | None |
| Footer | None |
| Buttons | None |

Body text (paste exactly; `{{1}}`–`{{7}}` are filled per handoff episode):

```text
Patient needs reception at {{1}}. Patient: {{2}}. Phone: {{3}}. Reason: {{4}}. Last message: {{5}}. Time: {{6}}. Appointment: {{7}}. Please reply to the patient on WhatsApp.
```

Sample values Meta asks for during creation:

| Variable | Meaning | Sample |
|---|---|---|
| `{{1}}` | Clinic name | `Test Clinic` |
| `{{2}}` | Patient name | `Test Patient` |
| `{{3}}` | Patient phone (full, staff only) | `+919800000001` |
| `{{4}}` | Handoff reason (escalations add a reminder marker) | `Unrecognised message` |
| `{{5}}` | Last patient message summary | `what are your fees?` |
| `{{6}}` | Handoff time, clinic-local | `27 Dec 2026, 3:30 PM` |
| `{{7}}` | Active appointment context | `Dr A, 28 Dec 2026, 10:00 AM - 11:00 AM (BOOKED_EXPECTED)` |

Rules baked into the code and this text:

- **Full patient phone only in the staff message.** Application logs mask
  patient and staff numbers and never carry the patient name or message
  summary. Only numbers configured per clinic via the admin
  `handoff-contacts` API receive alerts.
- **One template for initial alerts and escalations.** Re-notifies reuse
  this template with a `(reminder N, still waiting)` marker in `{{4}}`, so
  no second template needs approval.
- **Parameters are single-line.** The code flattens whitespace/newlines
  and truncates the summary before sending, per Meta's parameter rules.
- **Until this template is approved, staff alerts outside the 24-hour
  window fail at Meta** and the notification row records the failure
  (visible on the admin handoff-episodes list, retried with backoff, then
  terminally `FAILED`). Approving this template — and configuring at
  least one staff contact per clinic — is required before a pilot clinic
  can rely on handoff alerts. A clinic with no staff contact configured
  records a `NO_STAFF_CONTACT` failure per episode instead of alerting.

## `handoff_staff_reply_v1` (issue #26)

A staff reply (and the return-to-bot notice) goes to the patient as
free-form text while the patient is inside Meta's 24-hour
customer-service window — the normal case, since the patient just
messaged the clinic. Outside that window (staff replying to a handoff
opened more than a day ago) only an approved Utility template can reach
the patient, so the same content is sent through this template. Create
it in WhatsApp Manager with exactly these settings. Name, language and
variable count/order are a contract with `StaffReplyTemplate`.

| Setting | Value |
|---|---|
| Category | **Utility** (reply to an existing patient conversation; no promotional content) |
| Name | `handoff_staff_reply_v1` |
| Language | English (`en`) |
| Header | None |
| Footer | None |
| Buttons | None |

Body text (paste exactly; `{{1}}`–`{{2}}` are filled per send):

```text
Hello, this is {{1}}. {{2}}
```

Sample values Meta asks for during creation:

| Variable | Meaning | Sample |
|---|---|---|
| `{{1}}` | Clinic name | `Test Clinic` |
| `{{2}}` | Staff message (or the return-to-bot notice) | `Your report is ready. Please visit the clinic to collect it.` |

Rules baked into the code and this text:

- **One template for staff replies and the return-to-bot notice.** The
  notice text ("You're back with the booking assistant — type menu
  anytime.") is the `{{2}}` parameter, so no second template needs
  approval.
- **Parameters are single-line.** The staff text is flattened
  (newlines/tabs collapsed) and truncated to 1024 characters for the
  template form, per Meta's parameter rules; the audit row keeps the
  reply exactly as staff wrote it. Inside the 24-hour window the
  free-form text is sent exactly as written.
- **Until this template is approved, staff replies outside the 24-hour
  window fail at Meta** and the staff-action row records the failure
  (visible via the handoff-queue audit endpoint, retryable with the
  same `Idempotency-Key`). Replies inside the window do not need the
  template.
- **Keep `{{2}}` non-promotional.** Staff must not put offers or
  marketing copy in replies sent through this template; that would
  break its Utility categorisation.

## Configuration

Defaults match the templates above, so no configuration is needed for the
pilot. Override only if the approved template in Meta has a different
name/language (for example a `..._v2` after a wording change — Meta does not
let you edit an approved template's body in place):

| Variable | Default | Purpose |
|---|---|---|
| `WA_TEMPLATE_DOCTOR_UNAVAILABLE_NAME` | `doctor_unavailable_reschedule_v1` | Approved template name |
| `WA_TEMPLATE_DOCTOR_UNAVAILABLE_LANGUAGE` | `en` | Approved template language code |
| `WA_TEMPLATE_HANDOFF_ALERT_NAME` | `handoff_receptionist_alert_v1` | Approved handoff-alert template name |
| `WA_TEMPLATE_HANDOFF_ALERT_LANGUAGE` | `en` | Approved handoff-alert template language code |
| `WA_TEMPLATE_STAFF_REPLY_NAME` | `handoff_staff_reply_v1` | Approved staff-reply template name |
| `WA_TEMPLATE_STAFF_REPLY_LANGUAGE` | `en` | Approved staff-reply template language code |

These map to `whatsapp.templates.doctor-unavailable.*` /
`whatsapp.templates.handoff-alert.*` / `whatsapp.templates.staff-reply.*`
in `application.yaml`. A blank value
falls back to the default above.

## How a send flows

`DoctorUnavailableTemplate.send(...)` builds the message with
`MessageFactory.template(name, language, bodyParams, buttonPayloads)` and
hands it to `OutboundMessenger`, the same path as text/interactive messages:
a `PENDING` row in `t_outbound_messages` with message type `TEMPLATE` and
the caller's idempotency key, then the Meta Graph API call, then `SENT`
(with the wamid) or `FAILED` (with Meta's error code/message). A repeat call
with the same idempotency key sends nothing twice.

The handoff alert follows the same flow: entering `HUMAN_HANDOFF` (or an
emergency keyword) opens one episode and enqueues one alert per staff
contact in the conversation transaction (`t_handoff_episodes` /
`t_handoff_notifications`, migration V12); dispatch after commit sends
through `OutboundMessenger` with the notification's idempotency key
(`handoff:<episodeId>:<kind>:<escalationNumber>:<staffContactId>`), and
unacknowledged episodes escalate after the clinic's configured delay
(default 15 minutes).

Deciding *when* to send — consuming a `CONFIRMED` doctor-unavailability
record and notifying every affected patient — is the outbox/dispatch step of
issue #16, not this template support. The one non-responder reminder
(issue #18) reuses this same approved template and button payloads, under
its own idempotency key (`unavail-reminder:<unavailabilityId>:<appointmentId>`);
no second template needs Meta approval for it. Both button taps are handled by the
conversation flow: `cancelyes_<appointmentId>` cancels the affected
appointment (issue #15), and `resched_<appointmentId>` enters the booking
flow with the original doctor preselected (same-specialization alternatives
where supported) and swaps the appointments atomically on confirm, so the
original booking is never lost for a replacement that did not book
(issue #17).

Staff replies and the return-to-bot notice (issue #26) follow the same
flow: the audit row is inserted `PENDING` inside the session-locking
transaction, the send happens after commit through `OutboundMessenger`
with key `staff-reply:<sessionId>:<Idempotency-Key>` (or
`return-to-bot:<sessionId>:<Idempotency-Key>`), and the audit row is
completed `SENT`/`FAILED` with the outbound row link. Free-form text is
used only inside the patient's 24-hour window (latest inbound within
24 hours); otherwise the `handoff_staff_reply_v1` template above.
