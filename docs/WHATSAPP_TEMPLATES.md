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

## Configuration

Defaults match the template above, so no configuration is needed for the
pilot. Override only if the approved template in Meta has a different
name/language (for example a `..._v2` after a wording change — Meta does not
let you edit an approved template's body in place):

| Variable | Default | Purpose |
|---|---|---|
| `WA_TEMPLATE_DOCTOR_UNAVAILABLE_NAME` | `doctor_unavailable_reschedule_v1` | Approved template name |
| `WA_TEMPLATE_DOCTOR_UNAVAILABLE_LANGUAGE` | `en` | Approved template language code |

These map to `whatsapp.templates.doctor-unavailable.name` / `.language` in
`application.yaml`. A blank value falls back to the default above.

## How a send flows

`DoctorUnavailableTemplate.send(...)` builds the message with
`MessageFactory.template(name, language, bodyParams, buttonPayloads)` and
hands it to `OutboundMessenger`, the same path as text/interactive messages:
a `PENDING` row in `t_outbound_messages` with message type `TEMPLATE` and
the caller's idempotency key, then the Meta Graph API call, then `SENT`
(with the wamid) or `FAILED` (with Meta's error code/message). A repeat call
with the same idempotency key sends nothing twice.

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
