# Clinic portal appointment API (issue #34)

Reception runs the clinic day from the portal with these endpoints:
see the day by doctor/window, confirm arrivals, complete, mark
no-show, cancel, add walk-ins, and reschedule. Log in first
(`docs/CLINIC_AUTH.md`) and send `Authorization: Bearer <accessToken>`
on every call. **The clinic and role always come from the token** —
never send a `clinic_id`; one in a body/query is ignored. Another
clinic's ids answer **404**, role denial **403**, state conflicts
**409**, malformed requests **400**, all RFC 9457
`application/problem+json`.

Roles: `ADMIN`/`RECEPTION` manage every doctor of their clinic. A
`DOCTOR` user only sees and manages their own appointments — lists and
the day view are scoped to them automatically, and touching a
colleague's appointment/doctor is 403.

## Endpoints

```http
GET   /api/appointments?date=2026-12-28&doctorId=&status=&search=&page=0&size=20
GET   /api/appointments/day-view?date=2026-12-28&doctorId=
GET   /api/appointments/{id}
POST  /api/appointments
PATCH /api/appointments/{id}/status
POST  /api/appointments/{id}/reschedule
```

- **List** — `date` defaults to the clinic-local today. `doctorId`,
  `status` (any appointment status) and `search` (patient name
  substring, case-insensitive, or phone digits) are optional filters.
  Ordered by window start, doctor, queue position. Response:
  `{content, page, size, totalElements, totalPages}` (`size` 1–100).
- **Day view** — per doctor, per window: `capacity`, `bookedCount`,
  `seatsLeft`, window `status`/`bookable`, and the live `queue`
  (expected/arrived/awaiting-reschedule/overflow, in queue order;
  cancelled/completed/no-show are not queue). Doctors without windows
  that day are omitted.
- **Detail** — patient, doctor, window, `queuePosition`,
  `expectedTimeNote`, `status`, `source`, staff `notes`, and the
  `auditTrail` (who did what, when). `source` is where the booking
  came from: `WHATSAPP`, `WALK_IN` or `PORTAL` (migration V15;
  pre-portal appointments are backfilled `WHATSAPP`).

Appointment object (list item, detail adds `auditTrail`):

```json
{
  "id": "…", "clinicId": "…", "status": "BOOKED_EXPECTED",
  "source": "WALK_IN", "queuePosition": 2,
  "expectedTimeNote": "Expected ~10:15 AM (subject to queue)",
  "notes": null,
  "patient": {"id": "…", "name": "Rahul Sharma", "phone": "+919876543210"},
  "doctor":  {"id": "…", "name": "Dr A", "specialization": "General"},
  "window":  {"id": "…", "code": "MORNING", "date": "2026-12-28",
              "startTime": "10:00:00", "endTime": "11:00:00",
              "capacity": 4, "bookedCount": 2, "seatsLeft": 2},
  "windowStart": "10:00:00", "windowEnd": "11:00:00", "windowCapacity": 4,
  "createdAt": "…", "updatedAt": "…"
}
```

## Walk-in / portal booking

```http
POST /api/appointments
{"patientName": "Rahul Sharma", "patientPhone": "9876543210",
 "doctorId": "…", "windowId": "…", "source": "WALK_IN", "notes": "BP check"}
→ 201 appointment detail
```

- The patient is created-or-matched by phone **within the clinic**;
  a bare 10-digit (or trunk-0) Indian number is normalized to the
  `+91…` form WhatsApp patients are stored under, so a walk-in matches
  the same patient's chat record. A staff-typed name is kept with
  `STAFF_ENTERED` provenance and never overwrites a name the patient
  confirmed themselves.
- `source` defaults to `WALK_IN`; use `PORTAL` for staff bookings made
  ahead (phone-ins). Staff cannot claim `WHATSAPP` (400).
- The seat is taken through the same atomic booking path as WhatsApp,
  so walk-ins and chat bookings compete for the same capacity and
  never overbook. Full/blocked window → 409; the patient already
  having an appointment with that doctor that day → 409; unknown
  doctor/window in this clinic → 404; window of a different doctor or
  in the past (clinic-local) → 400. A failed booking leaves no trace (no half-created patient).
- `queuePosition` is assigned from the seat taken, exactly like a
  WhatsApp booking.

## Status transitions

```http
PATCH /api/appointments/{id}/status
{"status": "CONFIRMED"}
```

Staff targets: `CONFIRMED` (arrived), `COMPLETED`, `NO_SHOW`,
`CANCELLED`. State machine (anything else is 409, including
same-status and double-cancel):

| From | May move to |
|---|---|
| `BOOKED_EXPECTED` | `CONFIRMED`, `COMPLETED`, `NO_SHOW`, `CANCELLED` |
| `CONFIRMED` | `COMPLETED`, `NO_SHOW`, `CANCELLED` |
| `RESCHEDULE_REQUIRED` (doctor unavailable) | `CANCELLED` only — moving is reschedule |
| `OVERFLOW_REVIEW` | `CONFIRMED` (accept), `CANCELLED` (reject) |
| `CANCELLED` / `COMPLETED` / `NO_SHOW` | terminal |

Cancelling returns the seat **exactly once** (row lock + guarded
update), so the freed seat can immediately be booked again.
Completed/no-show keep their seat consumed. Staff cannot set
`BOOKED_EXPECTED`/`OVERFLOW_REVIEW`/`RESCHEDULE_REQUIRED` (400).

## Reschedule

```http
POST /api/appointments/{id}/reschedule
{"windowId": "…", "doctorId": "… (optional, must match the window)"}
→ 200 {"appointment": {…replacement…}, "previousAppointmentId": "…",
       "whatsappNotification": "SENT"}
```

The move is atomic: the replacement seat is taken, the original
cancelled and its seat returned, and the replacement inserted (keeping
the original `source` and staff note) in one transaction. A full,
blocked or unknown target leaves the original appointment untouched
(409/404); rescheduling into the same window is 400; a terminal or
overflow appointment cannot be moved (409). The patient already having
another appointment with the target doctor that day is 409.

After the move commits, the patient is notified on WhatsApp through
the idempotent outbound path (one message per replacement).
`whatsappNotification` reports `SENT`, `FAILED`,
`ALREADY_RECORDED`, `SKIPPED_OPTED_OUT` (patient opted out — never
messaged) or `SKIPPED_CLINIC_INACTIVE`. A failed/skipped notice never
undoes the move; reception should inform the patient another way.
Caveat: the notice is free-form text, so it only delivers inside
Meta's 24-hour customer-service window — an approved Utility template
is the production follow-up (see `docs/WHATSAPP_TEMPLATES.md`), the
same caveat as password reset.

## Audit

Every staff action — walk-in/portal creation, each status change, each
reschedule (recorded on both the original and the replacement) — is
written to `t_appointment_audit_event` in the same transaction as the
action, with actor user id/name/role, event type, from/to status and
ids-only detail (never patient names/phones). The trail for an
appointment is returned in its detail response as `auditTrail`,
oldest first.
