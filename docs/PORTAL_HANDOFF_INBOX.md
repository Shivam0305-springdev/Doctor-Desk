# Clinic portal human handoff inbox API (issue #37)

Reception clears the human-handoff queue entirely from the portal:
who is waiting, conversation context, reply from the portal, return
the patient to the bot. Log in first (`docs/CLINIC_AUTH.md`) and send
`Authorization: Bearer <accessToken>` on every call. **The clinic,
role and staff identity always come from the token** — never send a
`clinic_id`; one in a body/query is ignored. Another clinic's ids
answer **404**, role denial **403**, state/idempotency conflicts
**409**, malformed requests **400**, all RFC 9457
`application/problem+json`.

Roles: `ADMIN`/`RECEPTION` only. A `DOCTOR` user gets 403 — the
inbox is the front desk's queue and threads carry full patient
conversations.

An inbox item `id` is the handoff episode id (issues #25/#26 model,
no second handoff state). Status mapping:

| Portal status | Episode | Meaning |
|---|---|---|
| `WAITING` | `OPEN` | Nobody has taken the chat; escalation still running |
| `IN_PROGRESS` | `ACKNOWLEDGED` | A staff member (`assignedTo`) owns the chat |
| `RESOLVED` | `CLOSED` | Returned to bot / patient left / timed out |

## Endpoints

```http
GET  /api/handoffs?status=WAITING|IN_PROGRESS|RESOLVED&limit=100
GET  /api/handoffs/{id}
GET  /api/handoffs/{id}/messages?limit=100
POST /api/handoffs/{id}/read
POST /api/handoffs/{id}/reply     {"text": "..."}
POST /api/handoffs/{id}/resolve
```

- **List** — `status` optional (omit for all). Live items first,
  oldest waiting first; resolved after, most recently resolved first.
  `limit` 1–500, default 100. Response:
  `{items, counts: {waiting, inProgress, resolved}, pollAfterSeconds}`.
  Counts always cover the whole clinic inbox, whatever the filter.
- **Detail** — one item, same shape as a list item.
- **Messages** — conversation history (inbound + outbound,
  chronological, latest `limit` messages, `hasMore` when older ones
  exist). The full patient conversation is shown, not only the
  handoff window, so reception sees what the bot already discussed.
  Opening the thread **marks it read for the caller** (their
  `unreadCount` for the item becomes 0; other users are untouched).
- **Read** — mark read for the caller without fetching history.
- **Reply** — sends a WhatsApp message from the clinic number via
  the issue #26 staff service, marks the item `IN_PROGRESS` owned by
  the caller (a reply from a different staff member moves ownership,
  shift-handover style), and audits takeover + reply with the JWT
  identity. 201 for a new reply, 200 for an idempotent replay.
- **Resolve** — returns the patient to the bot: session back to
  `IDLE`/menu, patient notified on WhatsApp, audit entry. 201 new,
  200 replay. See "Resolve edge cases" below.

Inbox item:

```json
{
  "id": "…", "sessionId": "…", "clinicId": "…",
  "status": "WAITING", "episodeStatus": "OPEN",
  "reason": "UNRECOGNISED_TEXT",
  "patient": {"id": "…", "name": "Rahul Sharma", "phone": "+919876543210"},
  "patientName": "Rahul Sharma", "patientPhone": "+919876543210",
  "lastMessage": {"text": "what are your fees?", "direction": "INBOUND",
                  "type": "TEXT", "at": "…"},
  "lastMessageText": "what are your fees?", "lastMessageAt": "…",
  "waitingSince": "…", "openedAt": "…", "lastPatientMessageAt": "…",
  "unreadCount": 2,
  "assignedTo": null, "acknowledgedAt": null, "acknowledgedBy": null,
  "resolvedAt": null, "closeReason": null, "escalationCount": 1,
  "activeAppointmentId": "…", "appointmentSummary": "Dr A, …",
  "sessionState": "HUMAN_HANDOFF",
  "windowOpen": true, "windowExpiresAt": "…",
  "templateRequired": false, "windowWarning": null,
  "updatedAt": "…"
}
```

`reason` is why the patient was handed off: `RECEPTION_COMMAND`,
`UNRECOGNISED_TEXT`, `UNSUPPORTED_MEDIA`, `EMERGENCY`. Compute
"waiting for Xm" from `waitingSince` client-side.

**Unread** is per user: inbound patient messages after the caller's
read marker (migration V18), or since just before the episode opened
if they never opened it — so the triggering message counts, and one
receptionist reading a thread does not clear another's inbox. A new
patient message increments exactly the users who have not seen it.

Thread response: `{handoff, messages, hasMore, windowOpen,
windowExpiresAt, templateRequired, windowWarning, pollAfterSeconds}`.
Message:

```json
{"id": "…", "direction": "INBOUND", "sender": "PATIENT", "actor": null,
 "type": "TEXT", "text": "what are your fees?", "interactiveId": null,
 "status": "RECEIVED", "wamid": "…", "errorCode": null, "at": "…"}
```

`sender` is `PATIENT`, `BOT` (automated outbound) or `STAFF`
(`actor` names the staff member; `text` is exactly what they wrote).
Media/interactive inbound messages get a display label
(`Unsupported media: IMAGE`, `Selected: reception`) plus the raw
`type`/`interactiveId`. Outbound `status` mirrors the delivery log
(`PENDING|SENT|DELIVERED|READ|FAILED`).

## Polling contract (ETag / short poll)

List, detail and thread responses carry a strong `ETag` and
`Cache-Control: no-cache`, plus `pollAfterSeconds: 5`. Poll every
5 seconds sending `If-None-Match: <last ETag>`:

- unchanged → **304 Not Modified**, empty body, same `ETag`;
- changed (new patient message, unread change, assignment, status
  change, delivery update) → **200** with a new `ETag`.

The ETag is over the exact response content. SSE/WebSocket push is a
follow-up; this contract is the real-time story for now. CORS exposes
`ETag` and allows `If-None-Match` for the portal frontend.

## Reply, idempotency and the 24-hour window

Send an `Idempotency-Key` header (1–100 chars of `[A-Za-z0-9._:-]`,
e.g. a UUID per send-button intent) on reply and resolve. It is
generated and echoed in the response when absent. Retrying with the
same key **never messages the patient twice**: a sent reply/resolve
replays its original outcome (200, `replayed: true`), even after the
item has resolved. The same key with different reply text, or a key
already used on a different handoff for the same patient, is 409. A
recorded `FAILED` delivery is returned, not thrown — check
`deliveryStatus`/`wamid`/`messageKind` — and can be retried with the
same key.

Meta only allows free-form WhatsApp text within 24 hours of the
patient's last message. Every item/thread carries `windowOpen`,
`windowExpiresAt`, `templateRequired` and `windowWarning`:

- window open → reply goes as free-form text (`messageKind: TEXT`);
- window closed → `templateRequired: true` and `windowWarning`
  explains it; the reply automatically goes as the approved Utility
  template `handoff_staff_reply_v1` (`messageKind: TEMPLATE`, see
  `docs/WHATSAPP_TEMPLATES.md`). Show the warning in the composer so
  staff know the patient receives a template, not a plain message.

Replying to a resolved item (fresh key) is 409 — the patient is back
with the bot. While a handoff is live the bot stays silent; after
resolve it resumes cleanly from the menu.

## Resolve edge cases

- **Normal handoff** — session `HUMAN_HANDOFF` → `IDLE`, live
  episode closed `RETURNED_TO_BOT`, patient notified (template
  outside the 24-hour window). `returnedToBot: true`.
- **Alert-only episode** (e.g. an `EMERGENCY` alert whose session
  never entered handoff) or a **superseded episode** while a newer
  handoff for the same patient is live — resolve closes just that
  episode (`closeReason: RESOLVED_FROM_PORTAL`, audited, no patient
  notice; the bot or the newer handoff already owns the patient).
  `returnedToBot: false`. This is how reception clears stale alerts
  from the queue. Replying from such an item is 409 — open the live
  item instead.
- **Already resolved** with a different key → 409. Same key → replay.
- **Race with a patient message** — resolve and the conversation
  flow serialise on the session lock: the message is recorded during
  handoff (bot silent) and resolve then hands back, or resolve wins
  and the message is handled by the bot in `IDLE`. Nothing is lost
  and exactly one return notice is sent; a double resolve likewise
  sends one notice and 409s the loser.

## Audit

Takeover (explicit in #26, implicit on first portal reply, and on
ownership change), every reply and every resolve are audited in
`t_handoff_staff_actions` with the JWT staff identity and timestamp;
there are no silent state changes. The admin audit endpoint
(`GET /api/admin/clinics/{clinicId}/handoff-queue/{sessionId}/audit`)
shows the trail.
