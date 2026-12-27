package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Atomic reschedule against H2 (PostgreSQL mode), issue #17, wired through a
 * real Spring transaction manager so {@code @Transactional} really proxies
 * {@link BookingService}: on success the replacement is booked and the old
 * seat returned in one transaction; on any failure (full/unavailable
 * replacement, already booked that day, stale/duplicate action, or an insert
 * blowing up mid-transaction) the original appointment and its seat are
 * unchanged. DDL mirrors the columns and status check constraint of
 * migrations V2 + V5 that the reschedule path touches; Flyway stays disabled,
 * matching the existing test setup.
 */
class BookingServiceRescheduleTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID ALT_DOCTOR = UUID.randomUUID();
    private static final UUID PATIENT = UUID.randomUUID();
    private static final UUID OTHER_PATIENT = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcDataSource dataSource;
    private JdbcClient jdbc;
    private BookingRepository booking;
    private AnnotationConfigApplicationContext context;
    private BookingService service;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:booking-reschedule-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        booking = new BookingRepository(jdbc);
        createSchema();
        doctor(DOCTOR, "Dr A", "General");
        doctor(ALT_DOCTOR, "Dr Alt", "General");
        service = startService(booking);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    /** Builds the service as a Spring bean so @Transactional really proxies it. */
    private BookingService startService(BookingRepository repository) {
        if (context != null) {
            context.close();
        }
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(BookingRepository.class, () -> repository);
        context.registerBean(BookingService.class, () -> new BookingService(repository, new com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository(jdbc)));
        context.refresh();
        return context.getBean(BookingService.class);
    }

    @Test
    void successBooksReplacementCancelsOriginalAndReturnsOldSeatInOneTransaction() {
        UUID originalWindow = window(DOCTOR, DATE, 4, 2, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT,
                AppointmentStatus.RESCHEDULE_REQUIRED);
        UUID replacementWindow = window(ALT_DOCTOR, DATE.plusDays(1), 4, 1, true);

        // The entry lookup names the original doctor and specialization.
        assertThat(booking.findRescheduleRequired(CLINIC, PATIENT, original)).get()
                .satisfies(appt -> {
                    assertThat(appt.doctorId()).isEqualTo(DOCTOR);
                    assertThat(appt.doctorName()).isEqualTo("Dr A");
                    assertThat(appt.specialization()).isEqualTo("General");
                });

        BookingService.RescheduleResult result = service.reschedule(
                CLINIC, PATIENT, original, ALT_DOCTOR, replacementWindow, "Dr Alt");

        assertThat(result).isInstanceOf(BookingService.Rescheduled.class);
        BookingService.Booked booked = ((BookingService.Rescheduled) result).booked();
        assertThat(booked.queuePosition()).isEqualTo(2);
        assertThat(booked.date()).isEqualTo(DATE.plusDays(1));
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(statusOf(booked.appointmentId())).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(doctorOf(booked.appointmentId())).isEqualTo(ALT_DOCTOR);
        assertThat(bookedCount(originalWindow)).isEqualTo(1); // old seat returned exactly once
        assertThat(bookedCount(replacementWindow)).isEqualTo(2); // replacement seat taken
        assertThat(booking.findRescheduleRequired(CLINIC, PATIENT, original)).isEmpty();

        // Duplicate action on the same original: stale, nothing changes again.
        assertThat(service.reschedule(CLINIC, PATIENT, original, ALT_DOCTOR, replacementWindow, "Dr Alt"))
                .isInstanceOf(BookingService.Stale.class);
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(originalWindow)).isEqualTo(1);
        assertThat(bookedCount(replacementWindow)).isEqualTo(2);
        assertThat(appointmentCount(PATIENT)).isEqualTo(2);
    }

    @Test
    void fullReplacementWindowLeavesOriginalAndSeatUnchanged() {
        UUID originalWindow = window(DOCTOR, DATE, 4, 2, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT,
                AppointmentStatus.RESCHEDULE_REQUIRED);
        UUID fullWindow = window(DOCTOR, DATE.plusDays(1), 1, 1, true);

        assertThat(service.reschedule(CLINIC, PATIENT, original, DOCTOR, fullWindow, "Dr A"))
                .isInstanceOf(BookingService.Full.class);

        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(bookedCount(originalWindow)).isEqualTo(2);
        assertThat(bookedCount(fullWindow)).isEqualTo(1);
        assertThat(appointmentCount(PATIENT)).isEqualTo(1);
    }

    @Test
    void blockedReplacementWindowLeavesOriginalAndSeatUnchanged() {
        UUID originalWindow = window(DOCTOR, DATE, 4, 1, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT,
                AppointmentStatus.RESCHEDULE_REQUIRED);
        UUID blockedWindow = window(DOCTOR, DATE.plusDays(1), 4, 0, false);

        assertThat(service.reschedule(CLINIC, PATIENT, original, DOCTOR, blockedWindow, "Dr A"))
                .isInstanceOf(BookingService.Full.class);

        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(bookedCount(originalWindow)).isEqualTo(1);
        assertThat(bookedCount(blockedWindow)).isZero();
        assertThat(appointmentCount(PATIENT)).isEqualTo(1);
    }

    @Test
    void alreadyBookedSameDoctorSameDayLeavesOriginalUnchanged() {
        UUID originalWindow = window(DOCTOR, DATE, 4, 1, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT,
                AppointmentStatus.RESCHEDULE_REQUIRED);
        UUID replacementWindow = window(DOCTOR, DATE.plusDays(1), 4, 1, true);
        appointment(replacementWindow, DOCTOR, PATIENT, AppointmentStatus.BOOKED_EXPECTED);

        assertThat(service.reschedule(CLINIC, PATIENT, original, DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(BookingService.AlreadyBooked.class);

        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(bookedCount(originalWindow)).isEqualTo(1);
        assertThat(bookedCount(replacementWindow)).isEqualTo(1);
        assertThat(appointmentCount(PATIENT)).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(value = AppointmentStatus.class,
            names = {"BOOKED_EXPECTED", "CONFIRMED", "OVERFLOW_REVIEW",
                    "CANCELLED", "COMPLETED", "NO_SHOW"})
    void staleOriginalIsRejectedAndNothingChanges(AppointmentStatus status) {
        UUID originalWindow = window(DOCTOR, DATE, 4, 2, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT, status);
        UUID replacementWindow = window(DOCTOR, DATE.plusDays(1), 4, 0, true);

        assertThat(service.reschedule(CLINIC, PATIENT, original, DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(BookingService.Stale.class);

        assertThat(statusOf(original)).isEqualTo(status);
        assertThat(bookedCount(originalWindow)).isEqualTo(2);
        assertThat(bookedCount(replacementWindow)).isZero();
        assertThat(appointmentCount(PATIENT)).isEqualTo(1);
        assertThat(booking.findRescheduleRequired(CLINIC, PATIENT, original)).isEmpty();
    }

    @Test
    void anotherPatientOrClinicCannotRescheduleAffectedAppointment() {
        UUID originalWindow = window(DOCTOR, DATE, 4, 1, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT,
                AppointmentStatus.RESCHEDULE_REQUIRED);
        UUID replacementWindow = window(DOCTOR, DATE.plusDays(1), 4, 0, true);

        assertThat(service.reschedule(CLINIC, OTHER_PATIENT, original, DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(BookingService.Stale.class);
        assertThat(service.reschedule(OTHER_CLINIC, PATIENT, original, DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(BookingService.Stale.class);
        assertThat(service.reschedule(CLINIC, PATIENT, UUID.randomUUID(), DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(BookingService.Stale.class);
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(bookedCount(originalWindow)).isEqualTo(1);
        assertThat(bookedCount(replacementWindow)).isZero();

        // The owning patient in the owning clinic still can.
        assertThat(service.reschedule(CLINIC, PATIENT, original, DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(BookingService.Rescheduled.class);
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(originalWindow)).isZero();
        assertThat(bookedCount(replacementWindow)).isEqualTo(1);
    }

    @Test
    void replacementInsertFailureRollsBackSeatCancellationAndSeatReturn() {
        UUID originalWindow = window(DOCTOR, DATE, 4, 2, false);
        UUID original = appointment(originalWindow, DOCTOR, PATIENT,
                AppointmentStatus.RESCHEDULE_REQUIRED);
        UUID replacementWindow = window(DOCTOR, DATE.plusDays(1), 4, 1, true);

        BookingRepository failingInsert = new BookingRepository(jdbc) {
            @Override
            public UUID insertAppointment(UUID clinicId, UUID doctorId, UUID patientId, UUID windowId,
                                          int queuePosition, String expectedNote,
                                          AppointmentSource source) {
                throw new IllegalStateException("insert blew up");
            }
        };
        service = startService(failingInsert);

        assertThatThrownBy(() -> service.reschedule(
                CLINIC, PATIENT, original, DOCTOR, replacementWindow, "Dr A"))
                .isInstanceOf(IllegalStateException.class);

        // The whole transaction rolled back: the patient keeps the original
        // appointment and seat, and no replacement seat was consumed.
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(bookedCount(originalWindow)).isEqualTo(2);
        assertThat(bookedCount(replacementWindow)).isEqualTo(1);
        assertThat(appointmentCount(PATIENT)).isEqualTo(1);
    }

    @Test
    void releaseSeatReturnsSeatButNeverBelowZero() {
        UUID w = window(DOCTOR, DATE, 4, 1, true);

        booking.releaseSeat(w);
        assertThat(bookedCount(w)).isZero();

        booking.releaseSeat(w);
        assertThat(bookedCount(w)).isZero();
    }

    // ---------- schema / seed / read helpers ----------

    private void createSchema() {
        jdbc.sql("""
                CREATE TABLE t_doctor_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    name VARCHAR(150) NOT NULL, specialization VARCHAR(100),
                    is_active BOOLEAN NOT NULL DEFAULT TRUE)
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
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    patient_id UUID, slot_window_id UUID NOT NULL, queue_position INT,
                    expected_time_note VARCHAR(120),
                    status VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
                    source VARCHAR(20) NOT NULL DEFAULT 'WHATSAPP',
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_appointment_status
                        CHECK (status IN ('BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
                                          'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW')))
                """).update();
        // Mirrors V7/V8 outbox link + V9 audit (issue #24): reschedule audits
        // the patient response against any notifying unavailability.
        jdbc.sql("""
                CREATE TABLE t_notification_outbox (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    unavailability_id UUID NOT NULL, appointment_id UUID NOT NULL)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_unavailability_audit_event (
                    id UUID PRIMARY KEY, seq BIGINT GENERATED ALWAYS AS IDENTITY,
                    clinic_id UUID NOT NULL, unavailability_id UUID NOT NULL,
                    event_type VARCHAR(40) NOT NULL, actor VARCHAR(100), appointment_id UUID,
                    affected_count INT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
    }

    private void doctor(UUID id, String name, String specialization) {
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name, specialization) VALUES (:id, :c, :n, :s)")
                .param("id", id).param("c", CLINIC).param("n", name).param("s", specialization)
                .update();
    }

    private UUID window(UUID doctorId, LocalDate date, int capacity, int bookedCount, boolean bookable) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count, is_active, is_available, status)
                        VALUES (:id, :c, :d, :date, 'MORNING', :start, :end, :capacity, :booked,
                                :active, :available, :status)
                        """)
                .param("id", id).param("c", CLINIC).param("d", doctorId)
                .param("date", date)
                .param("start", LocalTime.of(10, 0)).param("end", LocalTime.of(11, 0))
                .param("capacity", capacity).param("booked", bookedCount)
                .param("active", bookable).param("available", bookable)
                .param("status", bookable ? "AVAILABLE" : "BLOCKED")
                .update();
        return id;
    }

    private UUID appointment(UUID windowId, UUID doctorId, UUID patientId, AppointmentStatus status) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position, status)
                        VALUES (:id, :c, :d, :p, :w, 1, :s)
                        """)
                .param("id", id).param("c", CLINIC).param("d", doctorId)
                .param("p", patientId).param("w", windowId).param("s", status.name())
                .update();
        return id;
    }

    private AppointmentStatus statusOf(UUID appointmentId) {
        return AppointmentStatus.fromDb(jdbc.sql(
                        "SELECT status FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(String.class).single());
    }

    private UUID doctorOf(UUID appointmentId) {
        return jdbc.sql("SELECT doctor_id FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(UUID.class).single();
    }

    private int bookedCount(UUID windowId) {
        return jdbc.sql("SELECT booked_count FROM t_slot_windows WHERE id = :id")
                .param("id", windowId).query(Integer.class).single();
    }

    private int appointmentCount(UUID patientId) {
        return jdbc.sql("SELECT COUNT(*) FROM t_appointment_master WHERE patient_id = :p")
                .param("p", patientId).query(Integer.class).single();
    }
}
