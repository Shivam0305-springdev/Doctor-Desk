# Doctor Desk — Cucumber BDD tests (skeleton)

Status: **skeleton, not yet runnable, not passing.** Feature files describe
real current behaviour (from `docs/SYSTEM_DESIGN.md` / develop). Step
definitions are wired conceptually to `ConversationService` with a fake
outbound messenger; every place that needs real code is marked `TODO` and
throws `UnsupportedOperationException` until wired. Do not claim green
until the wiring below is done and the run actually passes.

## Layout (copy into repo)

```
src/test/resources/features/
  booking.feature
  date-selection.feature
  cancel-and-my-appointments.feature
  handoff-emergency-menu.feature
  idempotency.feature
src/test/java/com/shivam/doctordesk/cucumber/
  CucumberTest.java            (JUnit Platform suite runner)
  BookingStepDefinitions.java  (steps + FakeOutboundMessenger + MutableClock)
```

## pom.xml dependencies to add (test scope)

Check latest 7.x versions compatible with Spring Boot 4.2.1 / Java 21
before pinning; keep versions in properties like the rest of the pom.

```xml
<properties>
  <cucumber.version>7.20.1</cucumber.version> <!-- verify latest -->
</properties>

<dependencies>
  <dependency>
    <groupId>io.cucumber</groupId>
    <artifactId>cucumber-java</artifactId>
    <version>${cucumber.version}</version>
    <scope>test</scope>
  </dependency>
  <dependency>
    <groupId>io.cucumber</groupId>
    <artifactId>cucumber-junit-platform-engine</artifactId>
    <version>${cucumber.version}</version>
    <scope>test</scope>
  </dependency>
  <!-- Only if you want Spring DI in step definitions: -->
  <dependency>
    <groupId>io.cucumber</groupId>
    <artifactId>cucumber-spring</artifactId>
    <version>${cucumber.version}</version>
    <scope>test</scope>
  </dependency>
  <dependency>
    <groupId>org.junit.platform</groupId>
    <artifactId>junit-platform-suite</artifactId>
    <scope>test</scope>
  </dependency>
</dependencies>
```

Notes:
- `junit-platform-suite` version is managed by the Spring Boot parent.
- Surefire already runs JUnit Platform; no extra plugin config expected.
  If features are not discovered, check `src/test/resources/features`
  is on the test classpath and the suite's `@SelectClasspathResource`.
- JaCoCo gate (70% line / 80% branch in `mvn verify`) will include any
  production code these tests touch; step-definition code itself is
  test code and not counted.

## Wiring checklist (skeleton → runnable)

1. Confirm exact public entry point WebhookProcessor calls on
   `ConversationService` and the `InboundMessage` shape; replace
   `patientSends` / `patientTaps` TODOs.
2. Replace placeholder interactive ids (`doctor_<id>`, `window_<id>`,
   `confirm_<id>`, `date_<iso>`) with the real id scheme from
   `MessageFactory` / `Replies`. Cancel id is known: `cancelyes_<id>`.
3. Replace copy assertions (`"full"`, `"confirmed"`, `"emergency"`)
   with exact strings from `Replies`, or assert on message kind +
   interactive ids instead of copy (more stable).
4. Copy a real emergency keyword from code into `sendsEmergency`.
5. Seeding: use H2 test profile + Flyway, or fake repositories.
   Prefer fakes for speed; keep 1–2 DB-backed scenarios for atomic
   `takeSeat` + wamid dedup (those guarantees live in SQL).
6. Timeouts need a controllable clock: if `ConversationService` uses
   `Instant.now()` / `LocalDate.now()` directly, inject `Clock`
   (small refactor, also helps DateInput tests). Pin "today" so
   typed-date examples like `25/12`, `25 Dec` are deterministic.
7. Reset state between scenarios (`@Before` hook): clear outbound
   fake, sessions, appointments, windows; reset clock + wamid seq.

## Run

```bash
./mvnw test -Dtest=CucumberTest
# single feature / tag once tagged:
./mvnw test -Dtest=CucumberTest -Dcucumber.filter.tags="@booking"
# full gate:
./mvnw verify
```

Report: `target/cucumber-report.html` (plugin configured in runner).

## Coverage of scenarios

- booking.feature — happy path, single-doctor skip, window full,
  already-booked duplicate, stale button re-prompt
- date-selection.feature — list pick, typed `kal`/`today`,
  unreadable date re-prompt (not handoff), past date
- cancel-and-my-appointments.feature — list, empty list, cancel
  returns seat, `cancelyes_<id>`, double-cancel safety
- handoff-emergency-menu.feature — free-text/media handoff, silence
  during handoff, menu exit, 12h timeout, reception, emergency
  (idle + mid-booking), 30-min flow reset
- idempotency.feature — duplicate webhook once-only, duplicate menu,
  outbound idempotency-key replay
