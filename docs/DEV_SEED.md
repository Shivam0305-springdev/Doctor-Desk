# Dev seed data and the consolidated Flyway baseline (issue #59)

## Layout

| Location | Profile | Contents |
|---|---|---|
| `src/main/resources/db/migration` | every profile | Schema only. `V1__init_schema.sql` holds every `CREATE TABLE` / `CREATE SEQUENCE` (25 tables, verbatim from the old V1–V19 scripts, in FK order); the later ALTER-only migrations keep their original numbers (`V5, V6, V8–V12, V15–V17, V19`). Version gaps are the removed create-table/seed scripts — Flyway tolerates gaps. |
| `src/main/resources/db/migration-dev` | `dev` only | `R__dev_seed_rich_context.sql`, a repeatable migration with rich demo data. Loaded via `application-dev.yaml`; the default/prod profile never sees it. |

The old `V4__seed_pilot_test_data.sql`, which seeded a pilot clinic in
**every** environment, is deleted. A fresh prod/default database now
gets schema and **no seed data**; a fresh dev database gets schema
plus the rich seed below.

## Run dev mode

```bash
docker compose up -d database        # or your local PostgreSQL
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

Portal logins seeded for the demo clinic (dev only — the password is
published here on purpose and must never be reused outside a laptop):

| Email | Role | Password |
|---|---|---|
| `admin@yerawada.example` | ADMIN | `DoctorDesk@123` |
| `reception@yerawada.example` | RECEPTION | `DoctorDesk@123` |
| `ananya@yerawada.example` | DOCTOR | `DoctorDesk@123` |
| `admin@kothrud.example` | ADMIN (second clinic) | `DoctorDesk@123` |

## What is seeded

Anchored to `CURRENT_DATE` at first run, deterministic (fixed UUIDs
and arithmetic patterns, no `random()`), all invented data:

- 2 clinics with full profiles (address, fee in paise, services, FAQ),
  6 doctors, schedule templates, holidays
- slot windows −14 to +30 days: weekday/weekend pattern, morning and
  evening, full/partial/empty capacity, unavailable and manually
  blocked windows
- 88 patients: repeat vs new, family bookings on one phone, duplicate
  phone-format variants for the merge flow, name-source variants,
  opted-out patients, Hindi/Hinglish/English/Marathi preferences
- 165 appointments: `CONFIRMED`, `BOOKED_EXPECTED`, `CANCELLED`,
  `COMPLETED`, `NO_SHOW`, `RESCHEDULE_REQUIRED`, `OVERFLOW_REVIEW`;
  WhatsApp, walk-in and portal sources
- doctor unavailability in every state with its audit trail,
  notification outbox (initial + reminder; sent/failed/queued/skipped),
  handoff episodes, staff actions, chat sessions, inbound/outbound
  messages (including ambiguous Hinglish), portal/directory/auth audits

That is enough context to answer questions like "busiest doctor this
week", "repeat patients", "pending reschedules" and "tomorrow's load"
from the seeded data alone, and for portal lists/charts to look real.

## Verify

```sql
SELECT count(*) FROM t_patient_master;      -- 88
SELECT status, count(*) FROM t_appointment_master GROUP BY status;
SELECT slot_date, count(*) FROM t_slot_windows
 WHERE slot_date = CURRENT_DATE + 1 GROUP BY slot_date;
SELECT count(*) FROM t_appointment_master
 WHERE status = 'RESCHEDULE_REQUIRED';
```

## Reset / re-anchor dates

The seed is idempotent (`ON CONFLICT DO NOTHING`) and Flyway re-runs
the repeatable migration only when its checksum changes, so dates stay
anchored to the first run. To re-anchor to today, reset the dev DB:

```bash
docker compose down -v && docker compose up -d database
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

## Existing databases (pre-consolidation)

This consolidation is a fresh-database baseline. A database that
already applied the old V1–V19 scripts will fail Flyway validation
(missing/changed scripts). There is no production database yet
(pre-pilot), so the supported path is the reset above. If a database
with real data ever needs to cross this boundary, verify its schema
matches the baseline, then baseline it instead of migrating:

```bash
flyway baseline -baselineVersion=19   # marks V1..V19 as applied
```

and only then deploy this code. Do not run the dev profile against
such a database: the seed would insert demo clinics into it.
