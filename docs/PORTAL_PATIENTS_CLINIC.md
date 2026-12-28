# Clinic portal patient directory & clinic settings API (issue #38)

Reception finds any patient in seconds, sees booking history and opt-out
status, fixes names/notes, merges duplicate phone-variant rows, and edits
the clinic profile patients and the AI service quote — without a deploy.
Log in first (`docs/CLINIC_AUTH.md`) and send
`Authorization: Bearer <accessToken>` on every call. **The clinic, role and
staff identity always come from the token** — never send a `clinic_id`; one
in a body/query is ignored. Another clinic's ids answer **404**, role denial
**403**, state conflicts **409**, malformed requests **400**, all RFC 9457
`application/problem+json`.

Roles: patient directory `ADMIN`/`RECEPTION` (a `DOCTOR` gets 403); clinic
profile reads every role, edits `ADMIN` only; CSV export `ADMIN` only.

## Patient directory

```http
GET   /api/patients?search=&optedOut=&page=0&size=20
GET   /api/patients/{id}?historyLimit=50
PATCH /api/patients/{id}            {"name": "...", "notes": "...", "optedOut": true}
POST  /api/patients/{id}/merge      {"duplicatePatientId": "..."}
```

- **List** — `search` matches a name substring (case-insensitive) or phone
  digits (`asha`, `98831`, `+91 98831` all work); `optedOut=true|false`
  filters; `page` 0-based, `size` 1–100. Response
  `{content, page, size, totalElements, totalPages}`; each patient carries
  `id, name, phone, nameSource, optedOut, optedOutAt, optOutSource,
  appointmentCount, lastAppointmentDate, createdAt, updatedAt`.
- **Detail** — the list fields plus `notes`, `upcomingCount` and
  `appointments` (history, most recent first, `historyLimit` 1–200):
  `{id, doctorId, doctorName, date, startTime, endTime, status, source,
  queuePosition, notes, createdAt}`.
- **Patch** — any subset, at least one field. A `name` edit is recorded
  with `nameSource=STAFF_ENTERED` (issue #31 provenance). `notes` is
  reception free text; `""` clears it. `optedOut` toggles the WhatsApp
  opt-out with `optOutSource=PORTAL`; clearing it re-enables messages.
  Every edit is audited (field names only, never the values).
- **Merge duplicates** — the path patient survives. Two rows are duplicates
  only when they are in the same clinic and their phones canonicalise to the
  same E.164 number (`9883146865`, `09883146865`, `919883146865`,
  `+91 98831 46865` are one patient); anything else is **409** and changes
  nothing, merging a patient into itself is **400**, another clinic's id is
  **404**. On merge: appointments and handoff episodes move to the survivor,
  the variant chat session moves to the canonical phone (dropped when a
  canonical session already exists), the duplicate row is deleted and the
  survivor's phone canonicalises. Name provenance wins by rank
  `PATIENT_CONFIRMED > STAFF_ENTERED > WHATSAPP_PROFILE` (ties keep the
  survivor), distinct notes concatenate, and **opt-out is OR-ed** — a STOP
  on either row keeps the merged patient opted out, with the earliest
  opt-out instant. Response: `{patient, mergedPatientId, appointmentsMoved,
  handoffEpisodesMoved}`.

## Opt-out (STOP)

A patient texting **STOP** (also `UNSUBSCRIBE`, `OPT OUT`) is recorded
`optedOut=true, optOutSource=STOP`, audited, and sent one confirmation.
From then on **every patient-bound outbound flow is blocked** at the single
`OutboundMessenger` gate — reminders, doctor-unavailability notices, portal
appointment notifications, staff replies and bot replies — including a STOP
recorded after a notice was already queued (the dispatcher records it
`FAILED`/`PATIENT_OPTED_OUT` for manual follow-up instead of retrying).
Only the STOP confirmation and the emergency safety reply still go out.
Staff-bound sends (handoff alerts, password resets) are never blocked by a
patient flag. The patient sends **START** (also `SUBSCRIBE`, `OPT IN`) to
opt back in; staff can also toggle `optedOut` in the directory. Opt-out
state is visible on every patient list/detail/export row.

## Clinic profile & AI context

```http
GET   /api/clinic            profile + settings (ETag / If-None-Match)
PATCH /api/clinic            {"name"|"displayName", "slotDurationMins", "address",
                              "city", "timezone", "contactPhone", "contactEmail",
                              "consultationFeePaise", "services": [...],
                              "faq": [{"question": "...", "answer": "..."}]}
GET   /api/clinic/context    versioned context for the AI service (ETag / 304)
```

`GET /api/clinic` keeps the issue #35 fields (`id, name, timezone,
displayPhone, slotDurationMins`) and adds `displayName` (= `name`),
`address, city, contactPhone, contactEmail, consultationFeePaise`
(integer paise — money never floats), `services`, `faq`, `profileVersion`
and `profileUpdatedAt`. Patch is `ADMIN`-only, any subset; `""` clears
address/city/contact fields, `[]` clears services/FAQ, `timezone` must be
an IANA zone id, `contactPhone` is canonicalised to E.164.

**Versioning for the AI service (#27).** Every actual profile change bumps
`profileVersion` exactly once (a no-change patch bumps and audits nothing)
and changes the strong `ETag: "clinic-profile-v<version>"`. The AI service
polls `GET /api/clinic/context` with a clinic JWT and
`If-None-Match: "clinic-profile-v<n>"` — unchanged answers **304** with no
body; changed answers the full context `{clinicId, name, displayName,
address, city, timezone, contactPhone, contactEmail, displayPhone,
consultationFeePaise, services, faq, profileVersion, profileUpdatedAt}`.
So clinic info edits reflect in bot/AI answers on the next fetch, without a
deploy. This is the context endpoint only — no AI/LLM logic lives here.

## CSV export (DPDP-aware)

```http
GET /api/exports/patients.csv?search=&optedOut=
GET /api/exports/appointments.csv?from=YYYY-MM-DD&to=YYYY-MM-DD
```

`ADMIN` only. Responses are `text/csv` attachments
(`Content-Disposition`, `Cache-Control: no-store`, `X-Export-Rows`,
`X-Export-Truncated`). Appointments default to the last 90 clinic-local
days, range capped at 366 days; both exports cap at 50,000 rows and flag
truncation instead of hiding it. **Every export writes an audit row**
(actor, row count, filters/range — never the exported PII) in the same
transaction, as do patient edits, merges, opt-out changes and profile
edits (`t_portal_directory_audit_event`, migration V19). CSV cells are
RFC 4180-escaped and spreadsheet formula-injection guarded.
