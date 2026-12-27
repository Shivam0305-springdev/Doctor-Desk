# Clinic portal doctor schedule & slot API (issue #35)

Clinics onboard doctors and edit their weekly schedule themselves —
no seed SQL — and the generated windows become bookable on WhatsApp.
Log in first (`docs/CLINIC_AUTH.md`) and send
`Authorization: Bearer <accessToken>` on every call. **The clinic and
role always come from the token** — never send a `clinic_id`; one in a
body/query is ignored. Another clinic's ids answer **404**, role
denial **403**, state conflicts **409**, malformed/overlapping input
**400**, all RFC 9457 `application/problem+json`.

Roles: `ADMIN`/`RECEPTION` manage every doctor of their clinic. A
`DOCTOR` user only sees and manages their own doctor record, schedule
and slots (lists are scoped to them; a colleague's id is 403) and
cannot create/delete doctors or activate/deactivate themselves.
Clinic settings edits are `ADMIN`-only.

## Capacity derivation (one source of truth)

- A doctor's **`consultMins`** drives capacity: a schedule window's
  capacity defaults to `floor(windowMinutes / consultMins)` unless
  staff send an explicit `capacity` for that window (override).
- A new doctor's `consultMins` defaults to the clinic
  **`slotDurationMins`** (`GET/PATCH /api/clinic`).
- `PUT /api/doctors/{id}/schedule` accepts `consultMins`, persists it
  on the doctor, and derives every window without explicit capacity
  from it. A window shorter than `consultMins` (derived capacity 0) is
  400 unless `capacity` is set explicitly.
- Changing `consultMins` on the doctor alone does **not** rewrite
  existing template capacities — save the schedule again to re-derive
  (the response warns about this).

## Endpoints

```http
GET    /api/doctors?activeOnly=
POST   /api/doctors                              onboard doctor (201)
GET    /api/doctors/{id}
PATCH  /api/doctors/{id}                         partial edit (PUT alias)
DELETE /api/doctors/{id}                         deactivate (soft delete)
GET    /api/doctors/{id}/schedule                active weekly template
PUT    /api/doctors/{id}/schedule                replace whole week
POST   /api/doctors/{id}/schedule/preview        impact preview, no save
POST   /api/doctors/{id}/schedule/templates      add one window (201)
PATCH  /api/doctors/{id}/schedule/templates/{templateId}
DELETE /api/doctors/{id}/schedule/templates/{templateId}
GET    /api/slots?doctorId=&from=&to=            generated windows
PATCH  /api/slots/{id}                           capacity / close / reset
POST   /api/slots/generate                       idempotent generation
GET    /api/clinic
PATCH  /api/clinic                               {name?, slotDurationMins?}
```

### Doctors

```http
POST /api/doctors
{"name": "Dr A", "specialisation": "General", "consultMins": 15}
→ 201 {"id": "…", "clinicId": "…", "name": "Dr A",
       "specialization": "General", "specialisation": "General",
       "consultMins": 15, "active": true, "warnings": […]}
```

`specialization` and `specialisation` are both accepted and both
returned. `DELETE` deactivates: generated unbooked future windows are
cancelled, booked windows stand, and `warnings` says how many live
bookings still need staff action. Reactivating (`PATCH {active:true}`)
regenerates bookable windows from the stored schedule. An inactive
doctor's schedule can be edited before reactivation; no windows are
generated while inactive.

### Weekly schedule

```http
PUT /api/doctors/{id}/schedule
{"consultMins": 15,
 "effectiveFrom": "2026-12-28",
 "templates": [
   {"dayOfWeek": "MONDAY", "start": "10:00", "end": "11:00"},
   {"dayOfWeek": "MONDAY", "startTime": "17:00", "endTime": "19:00",
    "capacity": 6, "windowCode": "EVENING"},
   {"dayOfWeek": "TUESDAY", "start": "10:00", "end": "10:45"}]}
→ 200 {"doctorId": "…", "consultMins": 15,
       "templates": [{"id": "…", "dayOfWeek": "MONDAY",
                      "windowCode": "MON_1000_1100",
                      "start": "10:00", "end": "11:00",
                      "startTime": "10:00", "endTime": "11:00",
                      "capacity": 4, "derivedCapacity": 4,
                      "effectiveFrom": "2026-12-28", "effectiveTo": null,
                      "active": true}, …],
       "generation": {"created": …, "updated": …, "cancelled": …, …},
       "impact": {…}, "warnings": […]}
```

- Split shifts are several windows for one day; a weekly off day has
  none. **Overlapping active windows are 400** (adjacent is fine), as
  is a duplicate window code with overlapping effective dates.
- `windowCode` may be omitted (derived, e.g. `MON_1000_1100`);
  `start`/`end` alias `startTime`/`endTime` (clinic-local `HH:mm`).
- Effective dates: per-window, else schedule-level, else clinic
  today / open-ended. The same window can be effective-dated twice
  with disjoint ranges (e.g. capacity 4 until 10 Jan, 8 from 11 Jan).
- PUT replaces the whole week: templates matched by `id` or
  `(dayOfWeek, windowCode)` are updated in place, templates missing
  from the submission are deactivated, an empty `templates` list
  clears the schedule. `GET …/schedule` returns the active template
  set (including future effective-dated windows).
- Saving reconciles future **unbooked** windows immediately (same
  generation as the scheduled sweep, issue #32). **Booked windows are
  never modified** — they keep their times/capacity and are reported
  in `impact`/`warnings` with the affected bookings.
- Granular `POST/PATCH/DELETE …/schedule/templates[/{id}]` add, edit
  (partial-friendly; stored capacity is kept unless `capacity` or a
  new `consultMins` is sent) and deactivate one window, with the same
  overlap validation.

### Impact preview

```http
POST /api/doctors/{id}/schedule/preview     (same body as the PUT)
→ 200 {"from": "2026-12-28", "to": "2027-01-11",
       "created": 3, "updated": 1, "cancelled": 2, "keptBooked": 1,
       "keptManualOverride": 0, "skippedHoliday": 0,
       "skippedUnavailable": 0, "unchanged": 5,
       "affectedWindows": [{"windowId": "…", "date": "2027-01-04",
                            "windowCode": "MON_1000_1100",
                            "start": "10:00", "end": "11:00",
                            "capacity": 4, "bookedCount": 1,
                            "change": "KEPT_BOOKED",
                            "proposedStart": null, …,
                            "detail": "No longer in the schedule, but…"}],
       "affectedBookings": [{"appointmentId": "…", "windowId": "…",
                             "date": "2027-01-04", "patientName": "…",
                             "patientPhone": "…", "status": "…",
                             "queuePosition": 1}],
       "warnings": […]}
```

Preview validates exactly like the save and mutates nothing. It
covers the generation horizon (default today + 14 days). `change` is
`CREATED` / `UPDATED` / `CANCELLED` / `KEPT_BOOKED` /
`KEPT_MANUAL_OVERRIDE` / `KEPT_BLOCKED`. The PUT response carries the
same `impact` computed before saving.

### Slots

```http
GET /api/slots?doctorId=…&from=2026-12-28&to=2027-01-04
→ 200 [{"id": "…", "doctorId": "…", "doctorName": "Dr A",
        "date": "2026-12-28", "windowCode": "MON_1000_1100",
        "start": "10:00", "end": "11:00",
        "startTime": "10:00", "endTime": "11:00",
        "capacity": 4, "bookedCount": 2, "seatsLeft": 2,
        "consultMins": 15, "status": "AVAILABLE",
        "active": true, "available": true, "closed": false,
        "bookable": true, "manualOverride": false,
        "scheduleTemplateId": "…"}]
```

`doctorId` is optional (whole clinic; a `DOCTOR` user is scoped to
their own), `from` defaults to clinic today, `to` to `from` + horizon
(max range 62 days). Cancelled/blocked windows are included with
their `status` so staff see the whole picture.

```http
PATCH /api/slots/{id}
{"capacity": 6}
{"closed": true, "acknowledgeBookings": true}
{"closed": false}
{"resetToTemplate": true}
→ 200 {"slot": {…}, "warnings": […], "affectedBookings": […]}
```

Defined behaviour when bookings exist:

- **Capacity shrink below the booked count is rejected 409** (the
  guard is also in SQL, so a racing booking cannot be overbooked).
  Shrinking to exactly the booked count is allowed and warned
  (window full). Growing is always allowed.
- **Closing a window with live bookings is rejected 409** unless
  `acknowledgeBookings=true`; then existing bookings stand, no new
  bookings are taken, and the response lists `affectedBookings` so
  staff can reschedule/cancel those patients. Closing an unbooked
  window needs no acknowledgement.
- Capacity/close edits are **manual overrides** (migration V16):
  template generation will not undo them on the next sweep.
  `resetToTemplate` hands the window back — an unbooked staff-closed
  window reopens and reconciles to the template; a booked window is
  never modified. Reopening is 409 while an open doctor
  unavailability covers the window or the doctor is inactive.
- Past windows can no longer be changed (409).

```http
POST /api/slots/generate
{"doctorId": "…", "horizonDays": 21}     (both optional)
→ 200 {"clinicId": "…", "doctorId": "…", "horizonDays": 21,
       "created": …, "updated": …, "cancelled": …, "existing": …, …}
```

Idempotent — the same code as the scheduled sweep: re-running creates
no duplicates and never resets `bookedCount`. No `doctorId` generates
the whole clinic (a `DOCTOR` user generates only their own);
`horizonDays` defaults to the configured horizon (14, range 1–90).

### Clinic settings

```http
GET   /api/clinic   → {"id": "…", "name": "City Clinic",
                       "timezone": "Asia/Kolkata",
                       "displayPhone": "+91…", "slotDurationMins": 20}
PATCH /api/clinic   {"slotDurationMins": 10}     (ADMIN only)
```

## Appointments slots-model fields

`GET /api/appointments` (issue #34) also carries the flat fields the
portal UI reads — `windowStart`, `windowEnd`, `windowCapacity`,
`expectedTimeNote` — mirroring the nested `window` object. See
`docs/PORTAL_APPOINTMENTS.md`.
