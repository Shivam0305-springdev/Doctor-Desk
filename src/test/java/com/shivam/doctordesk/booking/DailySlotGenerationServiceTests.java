package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.shivam.doctordesk.booking.DailySlotGenerationService.GenerationResult;
import com.shivam.doctordesk.booking.DailySlotGenerationService.WindowSpec;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Daily slot generation tests (issue #22) against H2 (PostgreSQL mode) with
 * DDL mirroring migrations V2 + V5 + V11 (template link column), wired through a real Spring transaction
 * manager so generation, unavailability reads and rollback are exercised,
 * not mocked. Flyway stays disabled, matching the existing test setup.
 */
class DailySlotGenerationServiceTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID OTHER_DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);

    /** Split-shift day like the V4 seed: two morning windows, one evening. */
    private static final List<WindowSpec> SCHEDULE = List.of(
            new WindowSpec("MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0), 4),
            new WindowSpec("MORNING_11_12", LocalTime.of(11, 0), LocalTime.of(12, 0), 4),
            new WindowSpec("EVENING_17_18", LocalTime.of(17, 0), LocalTime.of(18, 0), 4));

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcDataSource dataSource;
    private JdbcClient jdbc;
    private BookingRepository booking;
    private DoctorUnavailabilityRepository unavailability;
    private AnnotationConfigApplicationContext context;
    private DailySlotGenerationService service;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:daily-slot-generation-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        booking = new BookingRepository(jdbc);
        unavailability = new DoctorUnavailabilityRepository(jdbc);
        createSchema();
        seedClinicAndDoctors();
        service = startService(dataSource, new SlotWindowRepository(jdbc));
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    /** Builds the service as a Spring bean so @Transactional really proxies it. */
    private DailySlotGenerationService startService(DataSource dataSource,
                                                    SlotWindowRepository slotWindows) {
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(ClinicRepository.class, () -> new ClinicRepository(jdbc));
        context.registerBean(DoctorUnavailabilityRepository.class, () -> unavailability);
        context.registerBean(SlotWindowRepository.class, () -> slotWindows);
        context.registerBean(DailySlotGenerationService.class, () -> new DailySlotGenerationService(
                new ClinicRepository(jdbc), unavailability, slotWindows));
        context.refresh();
        return context.getBean(DailySlotGenerationService.class);
    }

    @Test
    void withoutUnavailabilityTheWholeScheduleIsGeneratedBookable() {
        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);

        assertThat(result.clinicId()).isEqualTo(CLINIC);
        assertThat(result.doctorId()).isEqualTo(DOCTOR);
        assertThat(result.date()).isEqualTo(DATE);
        assertThat(result.createdWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12", "EVENING_17_18");
        assertThat(result.createdCount()).isEqualTo(3);
        assertThat(result.skippedUnavailableWindowCodes()).isEmpty();
        assertThat(result.skippedUnavailableCount()).isZero();
        assertThat(result.existingWindowCodes()).isEmpty();
        assertThat(result.existingCount()).isZero();

        // Generated windows are immediately bookable through the booking read path.
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, DATE))
                .extracting(BookingRepository.SlotWindow::code)
                .containsExactly("MORNING_10_11", "MORNING_11_12", "EVENING_17_18");
        assertThat(windowCodes(DOCTOR, DATE))
                .containsExactly("MORNING_10_11", "MORNING_11_12", "EVENING_17_18");
    }

    @Test
    void partialDayUnavailabilitySkipsOnlyOverlappingWindows() {
        // 10:30-12:00 partly covers MORNING_10_11, fully covers MORNING_11_12,
        // and does not touch the evening window.
        unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(10, 30), LocalTime.of(12, 0),
                Kind.BREAK, null, "receptionist-1");

        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);

        assertThat(result.createdWindowCodes()).containsExactly("EVENING_17_18");
        assertThat(result.skippedUnavailableWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12");
        assertThat(result.existingWindowCodes()).isEmpty();
        // Skipped windows were not created at all, unaffected ones remain available.
        assertThat(windowCodes(DOCTOR, DATE)).containsExactly("EVENING_17_18");
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, DATE))
                .extracting(BookingRepository.SlotWindow::code)
                .containsExactly("EVENING_17_18");
    }

    @Test
    void windowsOnlyTouchingTheUnavailableRangeAtABoundaryAreGenerated() {
        // Unavailable 11:00-17:00: MORNING_10_11 ends exactly when it starts,
        // EVENING_17_18 starts exactly when it ends; only MORNING_11_12 is inside.
        unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(11, 0), LocalTime.of(17, 0),
                Kind.LEAVE, null, null);

        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);

        assertThat(result.createdWindowCodes()).containsExactly("MORNING_10_11", "EVENING_17_18");
        assertThat(result.skippedUnavailableWindowCodes()).containsExactly("MORNING_11_12");
        assertThat(windowCodes(DOCTOR, DATE)).containsExactly("MORNING_10_11", "EVENING_17_18");
    }

    @Test
    void fullDayUnavailabilitySkipsTheWholeDateButNotOtherDaysOrDoctors() {
        unavailability.insert(CLINIC, DOCTOR, DATE, null, null, Kind.LEAVE, null, null);

        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);
        GenerationResult nextDay = service.generateForDay(CLINIC, DOCTOR, DATE.plusDays(1), SCHEDULE);
        GenerationResult otherDoctor = service.generateForDay(CLINIC, OTHER_DOCTOR, DATE, SCHEDULE);

        assertThat(result.createdWindowCodes()).isEmpty();
        assertThat(result.skippedUnavailableWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12", "EVENING_17_18");
        assertThat(windowCodes(DOCTOR, DATE)).isEmpty();
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, DATE)).isEmpty();
        // The same schedule still generates for another date and another doctor.
        assertThat(nextDay.createdCount()).isEqualTo(3);
        assertThat(otherDoctor.createdCount()).isEqualTo(3);
        assertThat(windowCodes(DOCTOR, DATE.plusDays(1))).hasSize(3);
        assertThat(windowCodes(OTHER_DOCTOR, DATE)).hasSize(3);
    }

    @Test
    void draftAndNotifiedRecordsSkipButClosedRecordsDoNot() {
        var draft = unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0),
                LocalTime.of(11, 0), Kind.BREAK, null, null);
        var notified = unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(11, 0),
                LocalTime.of(12, 0), Kind.BREAK, null, null);
        unavailability.updateStatus(CLINIC, notified.id(), Status.NOTIFIED);
        var closed = unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(17, 0),
                LocalTime.of(18, 0), Kind.LEAVE, null, null);
        unavailability.updateStatus(CLINIC, closed.id(), Status.CLOSED);
        assertThat(draft.status()).isEqualTo(Status.DRAFT);

        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);

        assertThat(result.skippedUnavailableWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12");
        assertThat(result.createdWindowCodes()).containsExactly("EVENING_17_18");
    }

    @Test
    void multiplePartialRecordsEachSkipTheirOwnRange() {
        unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), LocalTime.of(11, 0),
                Kind.BREAK, null, null);
        unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(17, 30), LocalTime.of(19, 0),
                Kind.LEAVE, null, null);

        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);

        assertThat(result.createdWindowCodes()).containsExactly("MORNING_11_12");
        assertThat(result.skippedUnavailableWindowCodes())
                .containsExactly("MORNING_10_11", "EVENING_17_18");
    }

    @Test
    void rerunCreatesNoDuplicatesAndNeverResetsBookingsOrCapacity() {
        service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 3 WHERE window_code = 'MORNING_10_11'")
                .update();

        // Re-run with a changed capacity: existing windows must stay as they are.
        List<WindowSpec> changedCapacity = List.of(
                new WindowSpec("MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0), 6),
                new WindowSpec("MORNING_11_12", LocalTime.of(11, 0), LocalTime.of(12, 0), 6),
                new WindowSpec("EVENING_17_18", LocalTime.of(17, 0), LocalTime.of(18, 0), 6));
        GenerationResult rerun = service.generateForDay(CLINIC, DOCTOR, DATE, changedCapacity);

        assertThat(rerun.createdWindowCodes()).isEmpty();
        assertThat(rerun.existingWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12", "EVENING_17_18");
        assertThat(windowCodes(DOCTOR, DATE)).hasSize(3);
        assertThat(bookedCount("MORNING_10_11")).isEqualTo(3);
        assertThat(capacity("MORNING_10_11")).isEqualTo(4);
    }

    @Test
    void generationNeverResurrectsAWindowBlockedByUnavailability() {
        // Window already generated, then blocked by the #20 preview flow.
        service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);
        var record = unavailability.insert(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0),
                LocalTime.of(12, 0), Kind.BREAK, null, null);
        unavailability.blockAffectedWindows(record);

        GenerationResult rerun = service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE);

        assertThat(rerun.createdWindowCodes()).isEmpty();
        assertThat(rerun.skippedUnavailableWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12");
        assertThat(rerun.existingWindowCodes()).containsExactly("EVENING_17_18");
        // Blocked windows stay blocked and unbookable; evening stays open.
        assertThat(windowState("MORNING_10_11")).isEqualTo("false/false/BLOCKED");
        assertThat(windowState("MORNING_11_12")).isEqualTo("false/false/BLOCKED");
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, DATE))
                .extracting(BookingRepository.SlotWindow::code)
                .containsExactly("EVENING_17_18");
    }

    @Test
    void emptyScheduleIsANoOpAndUnsortedScheduleGeneratesInStartOrder() {
        GenerationResult empty = service.generateForDay(CLINIC, DOCTOR, DATE, List.of());
        assertThat(empty.createdCount()).isZero();
        assertThat(empty.skippedUnavailableCount()).isZero();
        assertThat(empty.existingCount()).isZero();
        assertThat(windowCodes(DOCTOR, DATE)).isEmpty();

        List<WindowSpec> shuffled = List.of(SCHEDULE.get(2), SCHEDULE.get(0), SCHEDULE.get(1));
        GenerationResult result = service.generateForDay(CLINIC, DOCTOR, DATE, shuffled);
        assertThat(result.createdWindowCodes())
                .containsExactly("MORNING_10_11", "MORNING_11_12", "EVENING_17_18");
    }

    @Test
    void invalidScheduleOrForeignDoctorGeneratesNothing() {
        List<WindowSpec> duplicateCode = List.of(
                new WindowSpec("MORNING", LocalTime.of(10, 0), LocalTime.of(11, 0), 4),
                new WindowSpec("MORNING", LocalTime.of(11, 0), LocalTime.of(12, 0), 4));
        List<WindowSpec> overlapping = List.of(
                new WindowSpec("A", LocalTime.of(10, 0), LocalTime.of(11, 30), 4),
                new WindowSpec("B", LocalTime.of(11, 0), LocalTime.of(12, 0), 4));
        List<WindowSpec> withNull = new ArrayList<>(SCHEDULE);
        withNull.add(null);

        assertThatThrownBy(() -> service.generateForDay(CLINIC, DOCTOR, DATE, duplicateCode))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate");
        assertThatThrownBy(() -> service.generateForDay(CLINIC, DOCTOR, DATE, overlapping))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlap");
        assertThatThrownBy(() -> service.generateForDay(CLINIC, DOCTOR, DATE, withNull))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.generateForDay(CLINIC, UUID.randomUUID(), DATE, SCHEDULE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generateForDay(OTHER_CLINIC, DOCTOR, DATE, SCHEDULE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generateForDay(null, DOCTOR, DATE, SCHEDULE))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.generateForDay(CLINIC, null, DATE, SCHEDULE))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.generateForDay(CLINIC, DOCTOR, null, SCHEDULE))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.generateForDay(CLINIC, DOCTOR, DATE, null))
                .isInstanceOf(NullPointerException.class);

        assertThat(windowCodes(DOCTOR, DATE)).isEmpty();
    }

    @Test
    void windowSpecValidation() {
        assertThatThrownBy(() -> new WindowSpec(null, LocalTime.of(10, 0), LocalTime.of(11, 0), 4))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new WindowSpec("  ", LocalTime.of(10, 0), LocalTime.of(11, 0), 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WindowSpec("X".repeat(31), LocalTime.of(10, 0),
                LocalTime.of(11, 0), 4)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WindowSpec("A", null, LocalTime.of(11, 0), 4))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new WindowSpec("A", LocalTime.of(10, 0), null, 4))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new WindowSpec("A", LocalTime.of(11, 0), LocalTime.of(11, 0), 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WindowSpec("A", LocalTime.of(12, 0), LocalTime.of(11, 0), 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WindowSpec("A", LocalTime.of(10, 0), LocalTime.of(11, 0), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WindowSpec("A", LocalTime.of(10, 0), LocalTime.of(11, 0), -1))
                .isInstanceOf(IllegalArgumentException.class);
        // Codes are trimmed so stray spaces cannot create a second identity.
        assertThat(new WindowSpec(" MORNING ", LocalTime.of(10, 0), LocalTime.of(11, 0), 4).code())
                .isEqualTo("MORNING");
    }

    @Test
    void failurePartWayRollsBackTheWholeDay() {
        SlotWindowRepository failing = new SlotWindowRepository(jdbc) {
            private int calls;

            @Override
            public boolean insertIfAbsent(UUID clinicId, UUID doctorId, LocalDate date,
                                          String windowCode, LocalTime start, LocalTime end,
                                          int capacity) {
                if (++calls == 2) {
                    throw new IllegalStateException("simulated failure while generating");
                }
                return super.insertIfAbsent(clinicId, doctorId, date, windowCode, start, end, capacity);
            }
        };
        context.close();
        service = startService(dataSource, failing);

        assertThatThrownBy(() -> service.generateForDay(CLINIC, DOCTOR, DATE, SCHEDULE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simulated failure");

        // The first window insert rolled back with the rest of the day.
        assertThat(windowCodes(DOCTOR, DATE)).isEmpty();
    }

    @Test
    void resultListsAreImmutableCopies() {
        List<String> created = new ArrayList<>(List.of("A"));
        GenerationResult result = new GenerationResult(CLINIC, DOCTOR, DATE,
                created, List.of("B"), List.of("C"));
        created.clear();

        assertThat(result.createdCount()).isEqualTo(1);
        assertThat(result.skippedUnavailableCount()).isEqualTo(1);
        assertThat(result.existingCount()).isEqualTo(1);
        assertThatThrownBy(() -> result.createdWindowCodes().add("X"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new GenerationResult(null, DOCTOR, DATE, List.of(), List.of(), List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GenerationResult(CLINIC, null, DATE, List.of(), List.of(), List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GenerationResult(CLINIC, DOCTOR, null, List.of(), List.of(), List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GenerationResult(CLINIC, DOCTOR, DATE, null, List.of(), List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GenerationResult(CLINIC, DOCTOR, DATE, List.of(), null, List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GenerationResult(CLINIC, DOCTOR, DATE, List.of(), List.of(), null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void unavailabilityOverlapRuleMatchesTheBlockingSql() {
        var partial = new DoctorUnavailabilityRepository.DoctorUnavailability(
                UUID.randomUUID(), CLINIC, DOCTOR, DATE,
                LocalTime.of(11, 0), LocalTime.of(12, 0), Kind.BREAK, null, Status.DRAFT,
                null, null, null);
        var fullDay = new DoctorUnavailabilityRepository.DoctorUnavailability(
                UUID.randomUUID(), CLINIC, DOCTOR, DATE, null, null, Kind.LEAVE, null,
                Status.DRAFT, null, null, null);

        assertThat(partial.overlaps(LocalTime.of(10, 0), LocalTime.of(11, 0))).isFalse();
        assertThat(partial.overlaps(LocalTime.of(12, 0), LocalTime.of(13, 0))).isFalse();
        assertThat(partial.overlaps(LocalTime.of(10, 30), LocalTime.of(11, 30))).isTrue();
        assertThat(partial.overlaps(LocalTime.of(11, 0), LocalTime.of(12, 0))).isTrue();
        assertThat(fullDay.overlaps(LocalTime.of(10, 0), LocalTime.of(11, 0))).isTrue();
        assertThatThrownBy(() -> partial.overlaps(null, LocalTime.of(11, 0)))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> partial.overlaps(LocalTime.of(10, 0), null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> partial.overlaps(LocalTime.of(11, 0), LocalTime.of(11, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- schema / seed / assertion helpers (DDL mirrors migrations V2 + V5) ----------

    private void createSchema() {
        jdbc.sql("""
                CREATE TABLE t_clinic_master (
                    id UUID PRIMARY KEY, name VARCHAR(150) NOT NULL,
                    wa_phone_number_id VARCHAR(64) NOT NULL, wa_display_phone VARCHAR(20) NOT NULL,
                    timezone VARCHAR(50) NOT NULL DEFAULT 'Asia/Kolkata',
                    slot_duration_mins INT NOT NULL DEFAULT 15,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, name VARCHAR(150) NOT NULL,
                    specialization VARCHAR(100), is_active BOOLEAN NOT NULL DEFAULT TRUE)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_unavailability (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    unavailable_date DATE NOT NULL, from_time TIME, to_time TIME,
                    kind VARCHAR(20) NOT NULL DEFAULT 'BREAK', reason_internal VARCHAR(500),
                    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT', created_by VARCHAR(100),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_unavailability_kind CHECK (kind IN ('BREAK', 'LEAVE')),
                    CONSTRAINT chk_unavailability_status CHECK (status IN ('DRAFT', 'CONFIRMED', 'NOTIFIED', 'CLOSED')),
                    CONSTRAINT chk_unavailability_time_range CHECK (
                        (from_time IS NULL AND to_time IS NULL)
                        OR (from_time IS NOT NULL AND to_time IS NOT NULL AND from_time < to_time)))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_slot_windows (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    slot_date DATE NOT NULL, window_code VARCHAR(30) NOT NULL,
                    start_time TIME NOT NULL, end_time TIME NOT NULL,
                    capacity INT NOT NULL DEFAULT 4, booked_count INT NOT NULL DEFAULT 0,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    is_available BOOLEAN NOT NULL DEFAULT TRUE,
                    status VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE',
                    schedule_template_id UUID,
                    manual_override BOOLEAN NOT NULL DEFAULT FALSE,
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT uq_slot_window UNIQUE (clinic_id, doctor_id, slot_date, window_code),
                    CONSTRAINT chk_slot_capacity
                        CHECK (capacity > 0 AND booked_count >= 0 AND booked_count <= capacity),
                    CONSTRAINT chk_slot_window_status
                        CHECK (status IN ('AVAILABLE', 'BLOCKED', 'UNAVAILABLE', 'CANCELLED')),
                    CONSTRAINT chk_slot_window_availability
                        CHECK ((is_available = TRUE AND status = 'AVAILABLE')
                            OR (is_available = FALSE AND status <> 'AVAILABLE')))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    patient_id UUID NOT NULL, slot_window_id UUID NOT NULL,
                    queue_position INT, expected_time_note VARCHAR(120),
                    status VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
    }

    private void seedClinicAndDoctors() {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, 'Clinic', 'pn-1', '+919800000000')")
                .param("id", CLINIC).update();
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, 'Other', 'pn-2', '+919800000001')")
                .param("id", OTHER_CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr A')")
                .param("id", DOCTOR).param("c", CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr B')")
                .param("id", OTHER_DOCTOR).param("c", CLINIC).update();
    }

    private List<String> windowCodes(UUID doctorId, LocalDate date) {
        return jdbc.sql("""
                        SELECT window_code FROM t_slot_windows
                        WHERE clinic_id = :c AND doctor_id = :d AND slot_date = :date
                        ORDER BY start_time, window_code
                        """)
                .param("c", CLINIC).param("d", doctorId).param("date", date)
                .query(String.class).list();
    }

    private int bookedCount(String windowCode) {
        return jdbc.sql("SELECT booked_count FROM t_slot_windows WHERE window_code = :code")
                .param("code", windowCode).query(Integer.class).single();
    }

    private int capacity(String windowCode) {
        return jdbc.sql("SELECT capacity FROM t_slot_windows WHERE window_code = :code")
                .param("code", windowCode).query(Integer.class).single();
    }

    private String windowState(String windowCode) {
        return jdbc.sql("""
                        SELECT is_active, is_available, status FROM t_slot_windows
                        WHERE window_code = :code
                        """)
                .param("code", windowCode)
                .query((rs, i) -> rs.getBoolean("is_active") + "/" + rs.getBoolean("is_available")
                        + "/" + rs.getString("status"))
                .single();
    }
}
