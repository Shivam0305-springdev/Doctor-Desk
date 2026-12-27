# Clinic portal doctor unavailability API (issue #36)

Doctors/reception mark unavailability (leave, emergency, partial day)
from the portal. This is the JWT-scoped portal surface over the
existing unavailability workflow (epic #13): impact preview, atomic
window blocking, `RESCHEDULE_REQUIRED` appointments, WhatsApp patient
notices with reschedule/cancel options, reminders/non-responder
follow-up, generator skipping, and audit. Log in first
(`docs/CLINIC_AUTH.md`) and send `Authorization: Bearer <accessToken>`
on every call. **The clinic and role always come from the token** —
never send a `clinic_id`; one in a body/query is ignored. Another
clinic's ids answer **404**, role denial **403**, state conflicts
**409**, malformed input **400**, all RFC 9457
`application/problem+json`.

Roles: `ADMIN`/`RECEPTION` manage every doctor of their clinic. A
`DOCTOR` user only manages their own unavailability (a colleague's id
is 403).

## Endpoints

```http
POST   /api/doctors/{id}/unavailability/preview        dry-run impact, no save
POST   /api/doctors/{id}/unavailability                mark unavailable (201)
GET    /api/doctors/{id}/unavailability?from=&to=&status=
GET    /api/doctors/{id}/unavailability/{uid}          record + current impact
POST   /api/doctors/{id}/unavailability/{uid}/preview  re-preview a draft
POST   /api/doctors/{id}/unavailability/{uid}/confirm  notify patients
DELETE /api/doctors/{id}/unavailability/{uid}          revoke future leave
GET    /api/doctors/{id}/unavailability/{uid}/audit
GET    /api/doctors/{id}/unavailability/{uid}/non-responders?reason=&limit=
```

### Marking unavailable

```http
POST /api/doctors/{id}/unavailability/preview
{"date":"2026-12-29","fromTime":"10:30","toTime":"12:00","reason":"dentist"}
→ 200 {"doctorId":"…","date":"2026-12-29","fromTime":"10:30","toTime":"12:00",
       "fullDay":false,"kind":"BREAK","affectedWindowCount":2,
       "affectedWindows":[…],"affectedPatientCount":1,
       "affectedAppointments":[…],"warnings":[…]}

POST /api/doctors/{id}/unavailability
{"date":"2026-12-29","fullDay":true,"reason":"family function"}
→ 201 {… "status":"DRAFT","affectedPatientCount":2,
       "newlyBlockedWindowCount":2,"newlyMarkedAppointmentCount":2, …}

POST /api/doctors/{id}/unavailability/{uid}/confirm
→ 200 {… "status":"NOTIFIED","alreadyConfirmed":false,
       "enqueuedNotificationCount":2,"newlyEnqueuedCount":2, …}
```

- Body fields: `date` (alias `unavailableDate`), `fromTime`/`toTime`
  (aliases `start`/`end`, clinic-local `HH:mm`), `fullDay`, `kind`
  (`BREAK`/`LEAVE`), `reason` (alias `reasonInternal`, staff-only,
  never sent to patients), `confirm`.
- Omitting the times, or `fullDay:true`, is a full day. A partial
  range needs both times with `fromTime < toTime`; it affects every
  window it overlaps, including partly covered ones (a window ending
  exactly at `fromTime` or starting exactly at `toTime` is untouched).
- `kind` defaults to `LEAVE` (full day) / `BREAK` (partial).
- The date may be **today** (effective immediately — a partial range
  that already ended today is 400) or any future date; a past date is
  400. Marking an inactive doctor is 409.
- **Preview is a dry run**: reception sees exactly the affected
  windows (`affectedWindows`, with capacity/bookedCount/status) and
  booked patients (`affectedAppointments`, with patient name/phone
  for staff) before anything is saved, blocked or marked. Zero
  bookings previews cleanly with zero counts.
- **Create** persists a `DRAFT` and atomically deactivates the
  overlapping windows and moves booked appointments to
  `RESCHEDULE_REQUIRED` — no patient is ever silently cancelled, and
  no new booking can take a blocked window. Patients are notified
  only on **confirm** (the response warns about this), or in the same
  call with `"confirm":true`.
- **Confirm** queues one WhatsApp notice per affected patient with
  reschedule/cancel buttons and marks the record `NOTIFIED`.
  Confirming again is idempotent (`alreadyConfirmed:true`, nothing
  queued twice). Confirming a revoked record is 409.
- Future slot generation skips open unavailability ranges (full day
  skips the date, partial skips overlapping windows), so leave marked
  beyond the generation horizon is honoured when windows are
  generated.

### List / get

`GET …/unavailability` returns the doctor's records soonest first,
optionally filtered by `from`/`to` (inclusive dates) and `status`
(`DRAFT`/`CONFIRMED`/`NOTIFIED`/`CLOSED`). List rows carry no impact;
`GET …/{uid}` and the preview/create/confirm responses carry
`affectedWindowCount`, `affectedWindows`, `affectedPatientCount` /
`affectedAppointmentCount` and `affectedAppointments`.

### Revoke (DELETE)

```http
DELETE /api/doctors/{id}/unavailability/{uid}
→ 200 {"unavailability":{… "status":"CLOSED"},"revoked":true,
       "alreadyRevoked":false,"restoredWindowCount":2,
       "restoredAppointmentCount":1,"patientsNotified":false,
       "generation":{…},"warnings":[…]}
```

- Only a not-yet-over range can be revoked (past date, or a partial
  range that ended earlier today, is 409). Revoking twice is a no-op
  (`alreadyRevoked:true`).
- Still-**future** blocked windows reopen; past windows stay blocked
  (history is never rewritten), and windows another open
  unavailability still covers stay blocked. For a future date,
  windows generation had skipped while the leave was open are
  regenerated (`generation.created`).
- If patients were **never notified** (draft), appointments the
  draft marked go back to `BOOKED_EXPECTED` (the original
  booked/confirmed distinction is not stored). If patients **were
  notified**, their appointments stay `RESCHEDULE_REQUIRED` until
  they reschedule/cancel or reception follows up — the response sets
  `patientsNotified:true` and warns.

### Audit and non-responders

`GET …/{uid}/audit` returns who marked it (`createdBy`), who
confirmed it (`confirmedBy`/`confirmedAt`), when, the staff `reason`,
notification totals (`patientsNotified`, `noticesQueued/Sent/Failed/
Skipped`, `remindersQueued`), patient responses
(`patientsRescheduled/Cancelled/AwaitingResponse`) and the event
trail (`CREATED`, `PREVIEWED`, `CONFIRMED`,
`NOTIFICATIONS_ENQUEUED`, `PATIENT_RESCHEDULED`, `PATIENT_CANCELLED`,
`REVOKED`).

`GET …/{uid}/non-responders` is reception's manual-contact list for
the record: `FAILED_DELIVERY` notices and `NON_RESPONDER` patients
(notified, reminder delay passed, still no decision). Filter with
`?reason=` and bound with `?limit=` (1–500). A patient who
reschedules or cancels drops off immediately.
