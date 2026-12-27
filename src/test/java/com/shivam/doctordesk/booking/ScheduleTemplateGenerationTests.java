package com.shivam.doctordesk.booking;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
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

import com.shivam.doctordesk.booking.ScheduleGenerationService.GenerationSummary;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ScheduleTemplate;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Schedule-template generation tests (issue #32) against H2 (PostgreSQL
 * mode) with DDL mirroring migrations V2 + V5 + V11, wired through a real
 * Spring transaction manager and a fixed clock: Monday 2026-12-28 10:00 in
 * Asia/Kolkata (04:30 UTC). Flyway stays disabled, matching the existing
 * test setup; the V11 SQL itself is guarded by a migration unit test.
 */
class ScheduleTemplateGenerationTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID OTHER_DOCTOR = UUID.randomUUID();
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 28);
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-12-28T04:30:00Z"), ZoneOffset.UTC);
    private static final Clinic CLINIC_RECORD =
            new Clinic(CLINIC, "Clinic", "pn-1", "+919800000000", IST, 15);

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcClient jdbc;
    private BookingRepository booking;
    private DoctorScheduleRepository schedules;
    private DoctorUnavailabilityRepository unavailability;
    private AnnotationConfigApplicationContext context;
    private ScheduleGenerationService generation;
    private DoctorScheduleService scheduleService;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:schedule-generation-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        booking = new BookingRepository(jdbc);
        schedules = new DoctorScheduleRepository(jdbc);
        unavailability = new DoctorUnavailabilityRepository(jdbc);
        createSchema();
        seedClinicsAndDoctors();
        startServices(dataSource, new ScheduleGenerationProperties(true, 14));
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    /** Builds the services as Spring beans so @Transactional really proxies them. */
    private void startServices(DataSource dataSource, ScheduleGenerationProperties properties) {
        if (context != null) {
            context.close();
        }
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        ClinicRepository clinics = new ClinicRepository(jdbc);
        SlotWindowRepository slotWindows = new SlotWindowRepository(jdbc);
        DailySlotGenerationService daily =
                new DailySlotGenerationService(clinics, unavailability, slotWindows);
        ScheduleGenerationService generationService = new ScheduleGenerationService(
                clinics, schedules, slotWindows, daily, properties, CLOCK);
        context.registerBean(ClinicRepository.class, () -> clinics);
        context.registerBean(DoctorScheduleRepository.class, () -> schedules);
        context.registerBean(SlotWindowRepository.class, () -> slotWindows);
        context.registerBean(DailySlotGenerationService.class, () -> daily);
        context.registerBean(ScheduleGenerationService.class, () -> generationService);
        context.registerBean(DoctorScheduleService.class,
                () -> new DoctorScheduleService(clinics, schedules, generationService));
        context.refresh();
        generation = context.getBean(ScheduleGenerationService.class);
        scheduleService = context.getBean(DoctorScheduleService.class);
    }

    private ScheduleTemplate insertTemplate(UUID doctorId, DayOfWeek day, String code,
                                            LocalTime start, LocalTime end, int capacity) {
        return schedules.insertTemplate(CLINIC, doctorId, day, code, start, end, capacity,
                MONDAY, null, true);
    }

    /** Mon-Sat split shifts (10-13, 17-20), Sunday off, straight into the repository. */
    private void insertMonSatSplitShifts(UUID doctorId) {
        for (DayOfWeek day : List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                DayOfWeek.THURSDAY, DayOfWeek.FRIDAY, DayOfWeek.SATURDAY)) {
            insertTemplate(doctorId, day, "MORNING_10_13", LocalTime.of(10, 0), LocalTime.of(13, 0), 12);
            insertTemplate(doctorId, day, "EVENING_17_20", LocalTime.of(17, 0), LocalTime.of(20, 0), 12);
        }
    }

    @Test
    void monSatTemplateGeneratesFourteenDaysAheadWithSplitShiftsAndWeeklyOff() {
        insertMonSatSplitShifts(DOCTOR);

        GenerationSummary summary = generation.generateClinic(CLINIC_RECORD);

        // Today (Mon 28 Dec) through today+14 (Mon 11 Jan) is 15 dates;
        // Sundays 3 + 10 Jan are weekly off, leaving 13 days x 2 windows.
        assertThat(summary.created()).isEqualTo(26);
        assertThat(summary.failures()).isZero();
        assertThat(windowCount(DOCTOR)).isEqualTo(26);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY))
                .extracting(BookingRepository.SlotWindow::code)
                .containsExactly("MORNING_10_13", "EVENING_17_20");
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, LocalDate.of(2027, 1, 3))).isEmpty();
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(14))).hasSize(2);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(15))).isEmpty();
        // Generated windows carry their template link.
        assertThat(jdbc.sql("SELECT COUNT(*) FROM t_slot_windows WHERE schedule_template_id IS NULL")
                .query(Integer.class).single()).isZero();
    }

    @Test
    void rerunCreatesNoDuplicatesAndNeverResetsBookedCount() {
        insertMonSatSplitShifts(DOCTOR);
        generation.generateClinic(CLINIC_RECORD);
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 5 WHERE slot_date = :d AND window_code = 'MORNING_10_13'")
                .param("d", MONDAY).update();

        GenerationSummary rerun = generation.generateAll("test-rerun");

        assertThat(rerun.created()).isZero();
        assertThat(rerun.updated()).isZero();
        assertThat(rerun.cancelled()).isZero();
        assertThat(windowCount(DOCTOR)).isEqualTo(26);
        assertThat(bookedCount(MONDAY, "MORNING_10_13")).isEqualTo(5);
    }

    @Test
    void creatingTemplateThroughServiceGeneratesImmediately() {
        var change = scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.MONDAY,
                "MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0), 4, MONDAY, null, true);

        // Mondays 28 Dec, 4 Jan, 11 Jan are inside today..today+14.
        assertThat(change.generation().created()).isEqualTo(3);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY)).hasSize(1);
        assertThat(change.template().windowCode()).isEqualTo("MORNING_10_11");
        assertThat(change.template().active()).isTrue();
    }

    @Test
    void capacityChangeAppliesToFutureUnbookedWindowsOnly() {
        ScheduleTemplate template = insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        generation.generateClinic(CLINIC_RECORD);
        // Book 3 of 4 seats on the first Monday.
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 3 WHERE slot_date = :d")
                .param("d", MONDAY).update();

        var change = scheduleService.updateTemplate(CLINIC_RECORD, template.id(), DayOfWeek.MONDAY,
                "MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0), 6, MONDAY, null, true);

        assertThat(change.generation().updated()).isEqualTo(2);
        assertThat(capacity(MONDAY, "MORNING_10_11")).isEqualTo(4);
        assertThat(bookedCount(MONDAY, "MORNING_10_11")).isEqualTo(3);
        assertThat(capacity(MONDAY.plusDays(7), "MORNING_10_11")).isEqualTo(6);
        assertThat(capacity(MONDAY.plusDays(14), "MORNING_10_11")).isEqualTo(6);
    }

    @Test
    void timingChangeAppliesToUnbookedWindowsAndBookedWindowKeepsItsTime() {
        ScheduleTemplate template = insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        generation.generateClinic(CLINIC_RECORD);
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 1 WHERE slot_date = :d")
                .param("d", MONDAY).update();

        scheduleService.updateTemplate(CLINIC_RECORD, template.id(), DayOfWeek.MONDAY,
                "MORNING", LocalTime.of(11, 0), LocalTime.of(12, 0), 4, MONDAY, null, true);

        assertThat(startTime(MONDAY, "MORNING")).isEqualTo(LocalTime.of(10, 0));
        assertThat(startTime(MONDAY.plusDays(7), "MORNING")).isEqualTo(LocalTime.of(11, 0));
    }

    @Test
    void deactivatingTemplateCancelsUnbookedKeepsBookedAndReactivatingRestores() {
        ScheduleTemplate template = insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        generation.generateClinic(CLINIC_RECORD);
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 2 WHERE slot_date = :d")
                .param("d", MONDAY).update();

        var deactivated = scheduleService.deactivateTemplate(CLINIC_RECORD, template.id());

        assertThat(deactivated.template().active()).isFalse();
        assertThat(deactivated.generation().cancelled()).isEqualTo(2);
        // Booked Monday stays bookable-state untouched; unbooked Mondays cancelled.
        assertThat(windowState(MONDAY, "MORNING_10_11")).isEqualTo("true/true/AVAILABLE");
        assertThat(windowState(MONDAY.plusDays(7), "MORNING_10_11")).isEqualTo("false/false/CANCELLED");
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(7))).isEmpty();

        var reactivated = scheduleService.updateTemplate(CLINIC_RECORD, template.id(),
                DayOfWeek.MONDAY, "MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0),
                4, MONDAY, null, true);

        assertThat(reactivated.generation().updated()).isEqualTo(2);
        assertThat(windowState(MONDAY.plusDays(7), "MORNING_10_11")).isEqualTo("true/true/AVAILABLE");
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(7))).hasSize(1);
    }

    @Test
    void holidayProducesNoWindowsCancelsUnbookedKeepsBookedAndRemovalRestores() {
        insertMonSatSplitShifts(DOCTOR);
        generation.generateClinic(CLINIC_RECORD);
        LocalDate holiday = MONDAY.plusDays(2); // Wednesday 30 Dec
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 1 WHERE slot_date = :d AND window_code = 'MORNING_10_13'")
                .param("d", holiday).update();

        var change = scheduleService.createHoliday(CLINIC_RECORD, holiday, "Clinic maintenance");

        assertThat(change.generation().skippedHoliday()).isEqualTo(2);
        assertThat(change.generation().cancelled()).isEqualTo(1);
        assertThat(windowState(holiday, "MORNING_10_13")).isEqualTo("true/true/AVAILABLE");
        assertThat(windowState(holiday, "EVENING_17_20")).isEqualTo("false/false/CANCELLED");

        var removed = scheduleService.deleteHoliday(CLINIC_RECORD, change.holiday().id());

        assertThat(removed.generation().updated()).isEqualTo(1);
        assertThat(windowState(holiday, "EVENING_17_20")).isEqualTo("true/true/AVAILABLE");
    }

    @Test
    void holidayKnownBeforeGenerationCreatesNoWindowsThatDay() {
        insertMonSatSplitShifts(DOCTOR);
        schedules.insertHoliday(CLINIC, MONDAY.plusDays(1), "Festival");

        GenerationSummary summary = generation.generateClinic(CLINIC_RECORD);

        assertThat(summary.skippedHoliday()).isEqualTo(2);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(1))).isEmpty();
        assertThat(windowCount(DOCTOR)).isEqualTo(24);
    }

    @Test
    void unavailabilitySkipsGenerationPartialAndFullDay() {
        insertMonSatSplitShifts(DOCTOR);
        // Partial: Tuesday morning covered, evening free. Full day: Wednesday.
        unavailability.insert(CLINIC, DOCTOR, MONDAY.plusDays(1),
                LocalTime.of(9, 0), LocalTime.of(14, 0), Kind.BREAK, null, null);
        unavailability.insert(CLINIC, DOCTOR, MONDAY.plusDays(2), null, null, Kind.LEAVE, null, null);

        GenerationSummary summary = generation.generateClinic(CLINIC_RECORD);

        assertThat(summary.skippedUnavailable()).isEqualTo(3);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(1)))
                .extracting(BookingRepository.SlotWindow::code)
                .containsExactly("EVENING_17_20");
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(2))).isEmpty();
    }

    @Test
    void effectiveRangeBoundsGeneration() {
        schedules.insertTemplate(CLINIC, DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                MONDAY.plusDays(7), MONDAY.plusDays(7), true);

        GenerationSummary summary = generation.generateClinic(CLINIC_RECORD);

        assertThat(summary.created()).isEqualTo(1);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY)).isEmpty();
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(7))).hasSize(1);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(14))).isEmpty();
    }

    @Test
    void overlappingTemplatesAreRejectedButAdjacentAndEffectiveDatedAreFine() {
        scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.MONDAY, "MORNING_10_13",
                LocalTime.of(10, 0), LocalTime.of(13, 0), 12, MONDAY, null, true);

        // Overlapping split shift.
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, DOCTOR,
                DayOfWeek.MONDAY, "MIDDAY_12_14", LocalTime.of(12, 0), LocalTime.of(14, 0),
                4, MONDAY, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlaps");
        // Same window code, disjoint time, overlapping effective range.
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, DOCTOR,
                DayOfWeek.MONDAY, "MORNING_10_13", LocalTime.of(17, 0), LocalTime.of(20, 0),
                4, MONDAY, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("window code");
        // Adjacent split shift is fine.
        scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.MONDAY, "AFTERNOON_13_16",
                LocalTime.of(13, 0), LocalTime.of(16, 0), 8, MONDAY, null, true);
        // Same code/time on another day is fine.
        scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.TUESDAY, "MORNING_10_13",
                LocalTime.of(10, 0), LocalTime.of(13, 0), 12, MONDAY, null, true);
        // Effective-dated replacement: old ends 3 Jan, new starts 4 Jan.
        ScheduleTemplate old = schedules.listTemplates(CLINIC, DOCTOR, true).stream()
                .filter(t -> t.dayOfWeek() == DayOfWeek.MONDAY && t.windowCode().equals("MORNING_10_13"))
                .findFirst().orElseThrow();
        scheduleService.updateTemplate(CLINIC_RECORD, old.id(), DayOfWeek.MONDAY, "MORNING_10_13",
                LocalTime.of(10, 0), LocalTime.of(13, 0), 12, MONDAY, LocalDate.of(2027, 1, 3), true);
        scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.MONDAY, "MORNING_10_13",
                LocalTime.of(10, 0), LocalTime.of(13, 0), 16, LocalDate.of(2027, 1, 4), null, true);
        assertThat(capacity(MONDAY, "MORNING_10_13")).isEqualTo(12);
        assertThat(capacity(MONDAY.plusDays(7), "MORNING_10_13")).isEqualTo(16);
    }

    @Test
    void invalidTemplatesAreRejected() {
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, DOCTOR,
                DayOfWeek.MONDAY, "X", LocalTime.of(11, 0), LocalTime.of(10, 0), 4, MONDAY, null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, DOCTOR,
                DayOfWeek.MONDAY, "X", LocalTime.of(10, 0), LocalTime.of(11, 0), 0, MONDAY, null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, DOCTOR,
                DayOfWeek.MONDAY, "  ", LocalTime.of(10, 0), LocalTime.of(11, 0), 4, MONDAY, null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, DOCTOR,
                DayOfWeek.MONDAY, "X", LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                MONDAY.plusDays(7), MONDAY, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("effectiveTo");
        assertThatThrownBy(() -> scheduleService.createTemplate(CLINIC_RECORD, UUID.randomUUID(),
                DayOfWeek.MONDAY, "X", LocalTime.of(10, 0), LocalTime.of(11, 0), 4, MONDAY, null, true))
                .isInstanceOf(DoctorNotInClinicException.class);
        assertThatThrownBy(() -> scheduleService.getTemplate(CLINIC_RECORD, UUID.randomUUID()))
                .isInstanceOf(ScheduleTemplateNotFoundException.class);
        assertThat(schedules.listTemplates(CLINIC, DOCTOR, false)).isEmpty();
    }

    @Test
    void inactiveTemplateMayOverlapButActivatingItRevalidates() {
        scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.MONDAY, "MORNING_10_13",
                LocalTime.of(10, 0), LocalTime.of(13, 0), 12, MONDAY, null, true);
        var inactive = scheduleService.createTemplate(CLINIC_RECORD, DOCTOR, DayOfWeek.MONDAY,
                "MIDDAY_12_14", LocalTime.of(12, 0), LocalTime.of(14, 0), 4, MONDAY, null, false);

        assertThat(inactive.template().active()).isFalse();
        assertThatThrownBy(() -> scheduleService.updateTemplate(CLINIC_RECORD,
                inactive.template().id(), DayOfWeek.MONDAY, "MIDDAY_12_14",
                LocalTime.of(12, 0), LocalTime.of(14, 0), 4, MONDAY, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlaps");
    }

    @Test
    void duplicateHolidayAndUnknownHolidayAreRejected() {
        scheduleService.createHoliday(CLINIC_RECORD, MONDAY.plusDays(1), "Festival");

        assertThatThrownBy(() -> scheduleService.createHoliday(
                CLINIC_RECORD, MONDAY.plusDays(1), "Again"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already has a holiday");
        assertThatThrownBy(() -> scheduleService.deleteHoliday(CLINIC_RECORD, UUID.randomUUID()))
                .isInstanceOf(ClinicHolidayNotFoundException.class);
        assertThat(scheduleService.listHolidays(CLINIC_RECORD, null, null)).hasSize(1);
        assertThatThrownBy(() -> scheduleService.listHolidays(
                CLINIC_RECORD, MONDAY.plusDays(7), MONDAY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void startupBackfillAndScheduledSweepGenerateAndDisabledIsANoOp() {
        insertMonSatSplitShifts(DOCTOR);

        generation.backfillOnStartup();
        assertThat(windowCount(DOCTOR)).isEqualTo(26);

        // Sweep after backfill is a no-op (idempotent).
        generation.scheduledSweep();
        assertThat(windowCount(DOCTOR)).isEqualTo(26);

        // Disabled: neither backfill nor sweep creates anything.
        jdbc.sql("DELETE FROM t_slot_windows").update();
        ScheduleGenerationService disabled = new ScheduleGenerationService(
                new ClinicRepository(jdbc), schedules, new SlotWindowRepository(jdbc),
                new DailySlotGenerationService(new ClinicRepository(jdbc), unavailability,
                        new SlotWindowRepository(jdbc)),
                new ScheduleGenerationProperties(false, 14), CLOCK);
        disabled.backfillOnStartup();
        disabled.scheduledSweep();
        assertThat(windowCount(DOCTOR)).isZero();
        // ...but an explicit run still works.
        assertThat(disabled.generateClinic(CLINIC_RECORD).created()).isEqualTo(26);
    }

    @Test
    void horizonIsConfigurableAndValidated() {
        assertThatThrownBy(() -> new ScheduleGenerationProperties(true, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScheduleGenerationProperties(true, 91))
                .isInstanceOf(IllegalArgumentException.class);

        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        ScheduleGenerationService week = new ScheduleGenerationService(
                new ClinicRepository(jdbc), schedules, new SlotWindowRepository(jdbc),
                new DailySlotGenerationService(new ClinicRepository(jdbc), unavailability,
                        new SlotWindowRepository(jdbc)),
                new ScheduleGenerationProperties(true, 7), CLOCK);

        // Mondays 28 Dec and 4 Jan only (today..today+7).
        assertThat(week.generateClinic(CLINIC_RECORD).created()).isEqualTo(2);
    }

    @Test
    void generationIsClinicTimezoneAware() {
        // 04:30 UTC is Monday 10:00 in Kolkata but still Sunday 23:30 in New York.
        UUID nyDoctor = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone, timezone) "
                        + "VALUES (:id, 'NY Clinic', 'pn-ny', '+12120000000', 'America/New_York')")
                .param("id", OTHER_CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr NY')")
                .param("id", nyDoctor).param("c", OTHER_CLINIC).update();
        schedules.insertTemplate(OTHER_CLINIC, nyDoctor, DayOfWeek.SUNDAY, "SUNDAY_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4, LocalDate.of(2026, 12, 27), null, true);
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MONDAY_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);

        generation.generateAll("test-timezones");

        // New York generation starts on its local Sunday 27 Dec...
        assertThat(booking.findOpenWindows(OTHER_CLINIC, nyDoctor, LocalDate.of(2026, 12, 27)))
                .hasSize(1);
        // ...while Kolkata starts Monday 28 Dec and has no Sunday window.
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY)).hasSize(1);
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, LocalDate.of(2026, 12, 27))).isEmpty();
    }

    @Test
    void inactiveDoctorGeneratedUnbookedWindowsAreCancelledBookedKept() {
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        generation.generateClinic(CLINIC_RECORD);
        jdbc.sql("UPDATE t_slot_windows SET booked_count = 1 WHERE slot_date = :d")
                .param("d", MONDAY).update();
        jdbc.sql("UPDATE t_doctor_master SET is_active = FALSE WHERE id = :d")
                .param("d", DOCTOR).update();

        GenerationSummary summary = generation.generateClinic(CLINIC_RECORD);

        assertThat(summary.cancelled()).isEqualTo(2);
        assertThat(windowState(MONDAY, "MORNING_10_11")).isEqualTo("true/true/AVAILABLE");
        assertThat(windowState(MONDAY.plusDays(7), "MORNING_10_11")).isEqualTo("false/false/CANCELLED");
    }

    @Test
    void seedWindowMatchingTemplateIsAdoptedManualAndBookedWindowsUntouched() {
        // Seed/manual windows with no template link.
        insertManualWindow(MONDAY, "MORNING_10_11", 2, 0);
        insertManualWindow(MONDAY, "MANUAL_ONLY", 3, 0);
        insertManualWindow(MONDAY.plusDays(7), "MORNING_10_11", 2, 2);
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 6);

        generation.generateClinic(CLINIC_RECORD);

        // Unbooked matching seed window adopted and brought to template capacity.
        assertThat(capacity(MONDAY, "MORNING_10_11")).isEqualTo(6);
        assertThat(jdbc.sql("SELECT schedule_template_id FROM t_slot_windows "
                        + "WHERE slot_date = :d AND window_code = 'MORNING_10_11'")
                .param("d", MONDAY).query(UUID.class).single()).isNotNull();
        // Manual window with no template is not generation's to touch.
        assertThat(capacity(MONDAY, "MANUAL_ONLY")).isEqualTo(3);
        assertThat(windowState(MONDAY, "MANUAL_ONLY")).isEqualTo("true/true/AVAILABLE");
        // Booked matching window keeps its capacity and bookings.
        assertThat(capacity(MONDAY.plusDays(7), "MORNING_10_11")).isEqualTo(2);
        assertThat(bookedCount(MONDAY.plusDays(7), "MORNING_10_11")).isEqualTo(2);
    }

    @Test
    void oneDoctorsBrokenTemplatesDoNotStopOtherDoctors() {
        // Overlapping templates inserted directly, bypassing service validation.
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "A_10_12", LocalTime.of(10, 0), LocalTime.of(12, 0), 4);
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "B_11_13", LocalTime.of(11, 0), LocalTime.of(13, 0), 4);
        insertTemplate(OTHER_DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);

        GenerationSummary summary = generation.generateClinic(CLINIC_RECORD);

        assertThat(summary.failures()).isEqualTo(1);
        assertThat(booking.findOpenWindows(CLINIC, OTHER_DOCTOR, MONDAY)).hasSize(1);
    }

    @Test
    void beyondHorizonWindowsAreReconciledButNotCreated() {
        ScheduleTemplate template = insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        // A window generated under a previously longer horizon, 4 Mondays out.
        LocalDate farMonday = MONDAY.plusDays(28);
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count, schedule_template_id)
                        VALUES (:id, :c, :d, :date, 'MORNING_10_11', TIME '10:00', TIME '11:00', 4, 0, :t)
                        """)
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", DOCTOR)
                .param("date", farMonday).param("t", template.id()).update();

        scheduleService.updateTemplate(CLINIC_RECORD, template.id(), DayOfWeek.MONDAY,
                "MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0), 6, MONDAY, null, true);

        // Far window updated to the new capacity...
        assertThat(capacity(farMonday, "MORNING_10_11")).isEqualTo(6);
        // ...but the Mondays between horizon end and it were not created.
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, MONDAY.plusDays(21))).isEmpty();
    }

    @Test
    void bookableDatesOnlyIncludeDatesWithAFreeUnendedWindow() {
        insertMonSatSplitShifts(DOCTOR);
        generation.generateClinic(CLINIC_RECORD);
        // Tuesday fully booked, Wednesday holiday-cancelled after generation.
        jdbc.sql("UPDATE t_slot_windows SET booked_count = capacity WHERE slot_date = :d")
                .param("d", MONDAY.plusDays(1)).update();
        scheduleService.createHoliday(CLINIC_RECORD, MONDAY.plusDays(2), "Festival");

        // At 10:00 IST today, the 10-13 window has not ended, so today counts.
        List<LocalDate> dates = booking.findBookableDates(
                CLINIC, DOCTOR, MONDAY, MONDAY.plusDays(6), LocalTime.of(10, 0));
        assertThat(dates).containsExactly(MONDAY, MONDAY.plusDays(3), MONDAY.plusDays(4),
                MONDAY.plusDays(5));

        // At 20:00 today both windows have ended, so today drops out.
        List<LocalDate> evening = booking.findBookableDates(
                CLINIC, DOCTOR, MONDAY, MONDAY.plusDays(6), LocalTime.of(20, 0));
        assertThat(evening).doesNotContain(MONDAY);
    }

    @Test
    void listTemplatesOrdersByDoctorThenWeekdayThenStart() {
        insertTemplate(DOCTOR, DayOfWeek.WEDNESDAY, "WED", LocalTime.of(10, 0), LocalTime.of(11, 0), 4);
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MON_LATE", LocalTime.of(17, 0), LocalTime.of(18, 0), 4);
        insertTemplate(DOCTOR, DayOfWeek.MONDAY, "MON_EARLY", LocalTime.of(10, 0), LocalTime.of(11, 0), 4);

        assertThat(scheduleService.listTemplates(CLINIC_RECORD, DOCTOR, false))
                .extracting(ScheduleTemplate::windowCode)
                .containsExactly("MON_EARLY", "MON_LATE", "WED");
        assertThatThrownBy(() -> scheduleService.listTemplates(
                CLINIC_RECORD, UUID.randomUUID(), false))
                .isInstanceOf(DoctorNotInClinicException.class);
    }

    // ---------- schema / seed / assertion helpers (DDL mirrors V2 + V5 + V11) ----------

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
                CREATE TABLE t_doctor_schedule (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    day_of_week VARCHAR(9) NOT NULL, window_code VARCHAR(30) NOT NULL,
                    start_time TIME NOT NULL, end_time TIME NOT NULL,
                    capacity INT NOT NULL DEFAULT 4,
                    effective_from DATE NOT NULL, effective_to DATE,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_doctor_schedule_day CHECK (day_of_week IN
                        ('MONDAY','TUESDAY','WEDNESDAY','THURSDAY','FRIDAY','SATURDAY','SUNDAY')),
                    CONSTRAINT chk_doctor_schedule_time_range CHECK (start_time < end_time),
                    CONSTRAINT chk_doctor_schedule_capacity CHECK (capacity > 0),
                    CONSTRAINT chk_doctor_schedule_effective_range CHECK
                        (effective_to IS NULL OR effective_to >= effective_from))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_clinic_holiday (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, holiday_date DATE NOT NULL,
                    name VARCHAR(150) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT uq_clinic_holiday UNIQUE (clinic_id, holiday_date))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_unavailability (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    unavailable_date DATE NOT NULL, from_time TIME, to_time TIME,
                    kind VARCHAR(20) NOT NULL DEFAULT 'BREAK', reason_internal VARCHAR(500),
                    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT', created_by VARCHAR(100),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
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

    private void seedClinicsAndDoctors() {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, 'Clinic', 'pn-1', '+919800000000')")
                .param("id", CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr A')")
                .param("id", DOCTOR).param("c", CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr B')")
                .param("id", OTHER_DOCTOR).param("c", CLINIC).update();
    }

    private void insertManualWindow(LocalDate date, String code, int capacity, int booked) {
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count)
                        VALUES (:id, :c, :d, :date, :code, TIME '10:00', TIME '11:00', :capacity, :booked)
                        """)
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", DOCTOR)
                .param("date", date).param("code", code)
                .param("capacity", capacity).param("booked", booked).update();
    }

    private int windowCount(UUID doctorId) {
        return jdbc.sql("SELECT COUNT(*) FROM t_slot_windows WHERE doctor_id = :d")
                .param("d", doctorId).query(Integer.class).single();
    }

    private int capacity(LocalDate date, String code) {
        return jdbc.sql("SELECT capacity FROM t_slot_windows WHERE slot_date = :d AND window_code = :code")
                .param("d", date).param("code", code).query(Integer.class).single();
    }

    private int bookedCount(LocalDate date, String code) {
        return jdbc.sql("SELECT booked_count FROM t_slot_windows WHERE slot_date = :d AND window_code = :code")
                .param("d", date).param("code", code).query(Integer.class).single();
    }

    private LocalTime startTime(LocalDate date, String code) {
        return jdbc.sql("SELECT start_time FROM t_slot_windows WHERE slot_date = :d AND window_code = :code")
                .param("d", date).param("code", code).query(LocalTime.class).single();
    }

    private String windowState(LocalDate date, String code) {
        return jdbc.sql("""
                        SELECT is_active, is_available, status FROM t_slot_windows
                        WHERE slot_date = :d AND window_code = :code
                        """)
                .param("d", date).param("code", code)
                .query((rs, i) -> rs.getBoolean("is_active") + "/" + rs.getBoolean("is_available")
                        + "/" + rs.getString("status"))
                .single();
    }
}
