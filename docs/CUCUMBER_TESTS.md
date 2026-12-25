# Doctor Desk — Cucumber BDD tests

Status: **wired and runnable.** 27 scenarios (26 + 1 scenario-outline example)
across 5 feature files run against the real `ConversationService` and
`BookingService`. No Spring context, no database, no network.

## How it works

`BookingStepDefinitions` constructs the real services with stateful in-memory
fakes that subclass the JDBC repositories (`ClinicRepository`,
`BookingRepository`, `SessionRepository`, `MessageLogRepository`, constructed
with a null `JdbcClient`; every method the flow calls is overridden).
`HandoffNotifier` is a counting subclass; the outbound-replay scenario uses
the real `OutboundMessenger` with a fake `WhatsAppClient`.

The fakes reproduce the semantics the conversation flow depends on: wamid
dedup, outbound idempotency keys, capacity-checked seat taking,
cancel-returns-seat (exactly once), session state/context persistence, and
session ageing for the 30-minute flow / 12-hour handoff timeouts.

What these tests do **not** prove — the guarantees that live in SQL itself:
atomic `UPDATE ... WHERE booked_count < capacity`, UNIQUE constraints, and
`FOR UPDATE` session locking. Those need DB integration tests against
PostgreSQL (see issue tracker). Scenarios that genuinely need that layer
should be tagged `@integration` (excluded from the default run, see
`CucumberTest`); none currently are.

## Layout

```
src/test/resources/features/
  booking.feature
  date-selection.feature
  cancel-and-my-appointments.feature
  handoff-emergency-menu.feature
  idempotency.feature
src/test/java/com/shivam/doctordesk/cucumber/
  CucumberTest.java            (JUnit Platform suite runner)
  BookingStepDefinitions.java  (steps + in-memory repository fakes)
```

## Dependencies (pom.xml, test scope)

Spring Boot 4.2.1 manages JUnit Jupiter 6.1.3 but does not manage Cucumber,
so Cucumber is pinned explicitly: **8.1.0**, the release targeting JUnit
6.1.3. `junit-platform-suite` needs no version (managed by the JUnit BOM
imported by the Boot parent). No `cucumber-spring`: step definitions wire
services manually, so no Spring context is started.

JaCoCo: no exclusion needed. Step definitions are test code (not counted);
the production code they exercise only adds coverage toward the
70% line / 80% branch gate in `mvn verify`.

## Run

```bash
./mvnw test -Dtest=CucumberTest
# single tag:
./mvnw test -Dtest=CucumberTest -Dcucumber.filter.tags="@booking"
# full gate:
./mvnw verify
```

Report: `target/cucumber-report.html` (plugin configured in the runner).

## Coverage of scenarios

- booking.feature — happy path, single-doctor skip, window full,
  already-booked duplicate, stale button re-prompt
- date-selection.feature — list pick, typed `kal`/`today`, unreadable date
  re-prompt (not handoff), past date
- cancel-and-my-appointments.feature — list, empty list, cancel returns
  seat, `cancelyes_<id>`, double-cancel safety
- handoff-emergency-menu.feature — free-text/media handoff, silence during
  handoff, menu exit, 12h timeout, reception, emergency (idle +
  mid-booking), 30-min flow reset
- idempotency.feature — duplicate webhook once-only, duplicate menu,
  outbound idempotency-key replay
