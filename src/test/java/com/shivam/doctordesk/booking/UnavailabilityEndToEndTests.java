package com.shivam.doctordesk.booking;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

import com.shivam.doctordesk.booking.BookingService.Booked;
import com.shivam.doctordesk.booking.DailySlotGenerationService.GenerationResult;
import com.shivam.doctordesk.booking.DailySlotGenerationService.WindowSpec;
import com.shivam.doctordesk.booking.UnavailabilityService.Confirmation;
import com.shivam.doctordesk.booking.UnavailabilityService.Preview;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.notification.NotificationDispatchProperties;
import com.shivam.doctordesk.notification.NotificationDispatcher;
import com.shivam.doctordesk.notification.UnavailabilityNotificationService;
import com.shivam.doctordesk.whatsapp.outbound.DoctorUnavailableTemplate;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #21: end-to-end safety proof for the doctor-unavailability workflow
 * (parent #13), wiring the real booking, unavailability, outbox/dispatch and
 * slot-generation services against H2 (PostgreSQL mode). The per-feature
 * suites cover each step in isolation; this class proves the combined
 * invariants staff and patients rely on:
 *
 * <ul>
 *   <li>nothing is sent and nothing is cancelled before staff confirmation;</li>
 *   <li>duplicate confirmation/dispatch never double-notifies;</li>
 *   <li>affected windows accept no new bookings, including under a
 *       concurrent booking racing the unavailability;</li>
 *   <li>stale reschedule/cancel button taps leave status and seat counts
 *       consistent (seat returned exactly once);</li>
 *   <li>failed delivery is recorded for follow-up, never silently dropped;</li>
 *   <li>the daily slot generator produces no windows inside an unavailable
 *       range, full-day or partial.</li>
 * </ul>
 */
class UnavailabilityEndToEndTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcClient jdbc;
    private BookingRepository bookingRepo;
    private DoctorUnavailableTemplate template;
    private AnnotationConfigApplicationContext context;
    private BookingService booking;
    private UnavailabilityService unavailability;
    private DailySlotGenerationService generator;
    private NotificationDispatcher dispatcher;
    private UnavailabilityAuditRepository audit;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:unavailability-e2e-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        bookingRepo = new BookingRepository(jdbc);
        template = mock(DoctorUnavailableTemplate.class);
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());
        createSchema();
        seedClinicAndDoctor();
        startServices(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    private void startServices(DataSource dataSource) {
        ClinicRepository clinics = new ClinicRepository(jdbc);
        DoctorUnavailabilityRepository unavailabilityRepo = new DoctorUnavailabilityRepository(jdbc);
        NotificationOutboxRepository outbox = new NotificationOutboxRepository(jdbc);
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(BookingService.class, () -> new BookingService(bookingRepo, new UnavailabilityAuditRepository(jdbc)));
        context.registerBean(UnavailabilityService.class, () -> new UnavailabilityService(
                unavailabilityRepo, clinics,
                new UnavailabilityNotificationService(outbox, Clock.systemUTC()),
                new UnavailabilityAuditRepository(jdbc)));
        context.registerBean(DailySlotGenerationService.class, () -> new DailySlotGenerationService(
                clinics, unavailabilityRepo, new SlotWindowRepository(jdbc)));
        context.refresh();
        booking = context.getBean(BookingService.class);
        unavailability = context.getBean(UnavailabilityService.class);
        generator = context.getBean(DailySlotGenerationService.class);
        audit = new UnavailabilityAuditRepository(jdbc);
        dispatcher = new NotificationDispatcher(outbox, clinics, template,
                new NotificationDispatchProperties(true, 20, 1000, 5, 30, 1800, 300),
                Clock.systemUTC());
    }

    @Test
    void fullWorkflowNeverCancelsOrSendsBeforeConfirmationAndDuplicatesAreHarmless() {
        UUID window = window(DATE, "MORNING", 9, 10, 4);
        UUID nextDay = window(DATE.plusDays(1), "MORNING", 9, 10, 4);
        UUID patient1 = patient("+919800000011");
        UUID patient2 = patient("+919800000012");
        Booked first = book(patient1, window);
        Booked second = book(patient2, window);
        assertThat(bookedCount(window)).isEqualTo(2);

        // Preview: windows blocked, appointments pending decision, but no
        // cancellation, no outbox row and no send before staff confirm.
        Preview preview = unavailability.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "internal only", "receptionist-1");
        assertThat(preview.affectedAppointmentIds())
                .containsExactlyInAnyOrder(first.appointmentId(), second.appointmentId());
        assertThat(statusOf(first.appointmentId())).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(second.appointmentId())).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(outboxCount()).isZero();
        verify(template, never()).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());

        // Affected window accepts no new booking after processing.
        UUID latePatient = patient("+919800000013");
        assertThat(booking.book(CLINIC, latePatient, DOCTOR, window, "Dr A"))
                .isInstanceOf(BookingService.Full.class);
        assertThat(bookedCount(window)).isEqualTo(2);

        // Confirm twice + dispatch twice: exactly one notice per patient.
        Confirmation confirmation = unavailability.confirm(CLINIC, preview.unavailability().id());
        Confirmation duplicate = unavailability.confirm(CLINIC, preview.unavailability().id());
        assertThat(confirmation.newlyEnqueuedCount()).isEqualTo(2);
        assertThat(duplicate.alreadyConfirmed()).isTrue();
        assertThat(duplicate.newlyEnqueuedCount()).isZero();
        assertThat(dispatcher.dispatchDue().sent()).isEqualTo(2);
        assertThat(dispatcher.dispatchDue().claimed()).isZero();
        verify(template, times(2)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
        // Still not cancelled: patients decide.
        assertThat(statusOf(first.appointmentId())).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);

        // Patient 1 reschedules atomically: replacement booked, original
        // cancelled, old seat returned exactly once.
        assertThat(booking.reschedule(CLINIC, patient1, first.appointmentId(), DOCTOR, nextDay, "Dr A"))
                .isInstanceOf(BookingService.Rescheduled.class);
        assertThat(statusOf(first.appointmentId())).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(window)).isEqualTo(1);
        assertThat(bookedCount(nextDay)).isEqualTo(1);
        // Stale repeat of the same button: nothing changes again.
        assertThat(booking.reschedule(CLINIC, patient1, first.appointmentId(), DOCTOR, nextDay, "Dr A"))
                .isInstanceOf(BookingService.Stale.class);
        assertThat(bookedCount(window)).isEqualTo(1);
        assertThat(bookedCount(nextDay)).isEqualTo(1);

        // Patient 2 cancels from the notice; duplicate cancel returns no
        // second seat and cannot drive the count negative.
        assertThat(bookingRepo.cancel(CLINIC, patient2, second.appointmentId())).isTrue();
        assertThat(bookedCount(window)).isZero();
        assertThat(bookingRepo.cancel(CLINIC, patient2, second.appointmentId())).isFalse();
        assertThat(bookedCount(window)).isZero();
        // Stale reschedule after cancel is rejected too.
        assertThat(booking.reschedule(CLINIC, patient2, second.appointmentId(), DOCTOR, nextDay, "Dr A"))
                .isInstanceOf(BookingService.Stale.class);
        assertThat(bookedCount(nextDay)).isEqualTo(1);
    }

    @Test
    void partialDayWorkflowLeavesUnaffectedWindowsBookable() {
        UUID morning = window(DATE, "MORNING", 9, 10, 4);
        UUID evening = window(DATE, "EVENING", 17, 18, 4);
        UUID patient1 = patient("+919800000021");
        Booked affected = book(patient1, morning);

        Preview preview = unavailability.createPreview(CLINIC, DOCTOR, DATE,
                LocalTime.of(9, 30), LocalTime.of(10, 30), Kind.BREAK, null, "receptionist-1");
        assertThat(preview.affectedWindowIds()).containsExactly(morning);
        unavailability.confirm(CLINIC, preview.unavailability().id());
        assertThat(dispatcher.dispatchDue().sent()).isEqualTo(1);

        UUID patient2 = patient("+919800000022");
        assertThat(booking.book(CLINIC, patient2, DOCTOR, morning, "Dr A"))
                .isInstanceOf(BookingService.Full.class);
        assertThat(booking.book(CLINIC, patient2, DOCTOR, evening, "Dr A"))
                .isInstanceOf(Booked.class);
        assertThat(statusOf(affected.appointmentId()))
                .isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void concurrentBookingRacingUnavailabilityNeverLeavesABookedAppointmentInABlockedWindow()
            throws Exception {
        for (int round = 0; round < 10; round++) {
            LocalDate date = DATE.plusDays(round);
            UUID window = window(date, "MORNING", 9, 10, 4);
            UUID racer = patient("+9198000010" + round);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<BookingService.Result> bookingFuture = pool.submit(() -> {
                    start.await();
                    return booking.book(CLINIC, racer, DOCTOR, window, "Dr A");
                });
                Future<Preview> previewFuture = pool.submit(() -> {
                    start.await();
                    return unavailability.createPreview(CLINIC, DOCTOR, date, null, null,
                            Kind.LEAVE, null, "receptionist-1");
                });
                start.countDown();
                BookingService.Result result = bookingFuture.get(30, TimeUnit.SECONDS);
                Preview preview = previewFuture.get(30, TimeUnit.SECONDS);

                if (result instanceof Booked booked) {
                    // Booking won the race: the preview must have seen and
                    // marked it, never left it silently booked.
                    assertThat(preview.affectedAppointmentIds()).contains(booked.appointmentId());
                    assertThat(statusOf(booked.appointmentId()))
                            .isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
                    assertThat(bookedCount(window)).isEqualTo(1);
                } else {
                    // Unavailability won: booking rejected, no seat taken.
                    assertThat(result).isInstanceOf(BookingService.Full.class);
                    assertThat(preview.affectedAppointmentIds()).isEmpty();
                    assertThat(bookedCount(window)).isZero();
                }
                // Either way the window is blocked for everyone afterwards.
                UUID late = patient("+9198000020" + round);
                assertThat(booking.book(CLINIC, late, DOCTOR, window, "Dr A"))
                        .isInstanceOf(BookingService.Full.class);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void failedDeliveryIsRecordedForFollowUpAndAppointmentIsNotCancelled() {
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.failed("131047", "re-engagement window closed"));
        UUID window = window(DATE, "MORNING", 9, 10, 4);
        UUID patient1 = patient("+919800000031");
        Booked booked = book(patient1, window);

        Preview preview = unavailability.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, null, "receptionist-1");
        unavailability.confirm(CLINIC, preview.unavailability().id());
        NotificationDispatcher.DispatchResult result = dispatcher.dispatchDue();

        assertThat(result.sent()).isZero();
        assertThat(result.retryScheduled() + result.failed()).isEqualTo(1);
        assertThat(statusOf(booked.appointmentId()))
                .isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        // The failure is persisted with its error, visible to follow-up (#18),
        // not silently dropped.
        String error = jdbc.sql("SELECT last_error_code FROM t_notification_outbox")
                .query(String.class).single();
        assertThat(error).isEqualTo("131047");
    }

    @Test
    void slotGeneratorSkipsUnavailableRangesFullDayAndPartial() {
        List<WindowSpec> schedule = List.of(
                new WindowSpec("MORNING", LocalTime.of(9, 0), LocalTime.of(10, 0), 4),
                new WindowSpec("EVENING", LocalTime.of(17, 0), LocalTime.of(18, 0), 4));

        // Partial-day: only the overlapping window is skipped.
        unavailability.createPreview(CLINIC, DOCTOR, DATE,
                LocalTime.of(9, 0), LocalTime.of(12, 0), Kind.BREAK, null, "receptionist-1");
        GenerationResult partial = generator.generateForDay(CLINIC, DOCTOR, DATE, schedule);
        assertThat(partial.skippedUnavailableCount()).isEqualTo(1);
        assertThat(partial.createdCount()).isEqualTo(1);
        assertThat(bookingRepo.findOpenWindows(CLINIC, DOCTOR, DATE))
                .extracting(BookingRepository.SlotWindow::code).containsExactly("EVENING");

        // Full-day on the next date: nothing is generated at all, and a
        // re-run stays a no-op instead of resurrecting windows.
        unavailability.createPreview(CLINIC, DOCTOR, DATE.plusDays(1), null, null,
                Kind.LEAVE, null, "receptionist-1");
        GenerationResult fullDay = generator.generateForDay(CLINIC, DOCTOR, DATE.plusDays(1), schedule);
        assertThat(fullDay.createdCount()).isZero();
        assertThat(fullDay.skippedUnavailableCount()).isEqualTo(2);
        assertThat(generator.generateForDay(CLINIC, DOCTOR, DATE.plusDays(1), schedule)
                .createdCount()).isZero();
        assertThat(bookingRepo.findOpenWindows(CLINIC, DOCTOR, DATE.plusDays(1))).isEmpty();
    }


    @Test
    void auditTrailRecordsCreatorConfirmerNotificationsAndPatientResponses() {
        UUID window = window(DATE, "MORNING", 9, 10, 4);
        UUID nextDay = window(DATE.plusDays(1), "MORNING", 9, 10, 4);
        UUID patient1 = patient("+919800000041");
        UUID patient2 = patient("+919800000042");
        Booked first = book(patient1, window);
        Booked second = book(patient2, window);

        Preview preview = unavailability.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "secret internal reason", "receptionist-1");
        unavailability.applyPreview(CLINIC, preview.unavailability().id(), "receptionist-2");
        unavailability.confirm(CLINIC, preview.unavailability().id(), "manager-1");
        // Duplicate confirmation audits nothing twice.
        unavailability.confirm(CLINIC, preview.unavailability().id(), "manager-2");
        dispatcher.dispatchDue();

        booking.reschedule(CLINIC, patient1, first.appointmentId(), DOCTOR, nextDay, "Dr A");
        booking.cancel(CLINIC, patient2, second.appointmentId());
        // Stale duplicate cancel audits nothing.
        booking.cancel(CLINIC, patient2, second.appointmentId());

        var events = audit.findByUnavailability(CLINIC, preview.unavailability().id());
        assertThat(events).extracting(UnavailabilityAuditRepository.AuditEvent::eventType)
                .containsExactly(
                        UnavailabilityAuditRepository.EventType.CREATED,
                        UnavailabilityAuditRepository.EventType.PREVIEWED,
                        UnavailabilityAuditRepository.EventType.CONFIRMED,
                        UnavailabilityAuditRepository.EventType.NOTIFICATIONS_ENQUEUED,
                        UnavailabilityAuditRepository.EventType.PATIENT_RESCHEDULED,
                        UnavailabilityAuditRepository.EventType.PATIENT_CANCELLED);
        assertThat(events.get(0).actor()).isEqualTo("receptionist-1");
        assertThat(events.get(0).affectedCount()).isEqualTo(2);
        assertThat(events.get(2).actor()).isEqualTo("manager-1");
        assertThat(events.get(3).affectedCount()).isEqualTo(2);
        assertThat(events.get(4).appointmentId()).isEqualTo(first.appointmentId());
        assertThat(events.get(5).appointmentId()).isEqualTo(second.appointmentId());
        // No internal reason or phone anywhere in the trail.
        assertThat(events.toString()).doesNotContain("secret internal reason", "919800000041");

        var summary = audit.summary(CLINIC, preview.unavailability().id()).orElseThrow();
        assertThat(summary.createdBy()).isEqualTo("receptionist-1");
        assertThat(summary.confirmedBy()).isEqualTo("manager-1");
        assertThat(summary.confirmedAt()).isNotNull();
        assertThat(summary.noticesQueued()).isEqualTo(2);
        assertThat(summary.noticesSent()).isEqualTo(2);
        assertThat(summary.noticesFailed()).isZero();
        assertThat(summary.patientsRescheduled()).isEqualTo(1);
        assertThat(summary.patientsCancelled()).isEqualTo(1);
        assertThat(summary.patientsAwaitingResponse()).isZero();
        // Cross-clinic summary is empty.
        assertThat(audit.summary(UUID.randomUUID(), preview.unavailability().id())).isEmpty();
    }

    private Booked book(UUID patientId, UUID windowId) {
        BookingService.Result result = booking.book(CLINIC, patientId, DOCTOR, windowId, "Dr A");
        assertThat(result).isInstanceOf(Booked.class);
        return (Booked) result;
    }

    private UUID patient(String phone) {
        // Direct insert: BookingRepository.upsertPatient uses Postgres
        // ON CONFLICT ... RETURNING, which H2 does not support.
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164) VALUES (:id, :c, :phone)")
                .param("id", id).param("c", CLINIC).param("phone", phone).update();
        return id;
    }

    private UUID window(LocalDate date, String code, int startHour, int endHour, int capacity) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count)
                        VALUES (:id, :c, :d, :date, :code, :start, :end, :capacity, 0)
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR).param("date", date)
                .param("code", code).param("start", LocalTime.of(startHour, 0))
                .param("end", LocalTime.of(endHour, 0)).param("capacity", capacity)
                .update();
        return id;
    }

    private AppointmentStatus statusOf(UUID appointmentId) {
        return AppointmentStatus.fromDb(jdbc.sql(
                        "SELECT status FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(String.class).single());
    }

    private int bookedCount(UUID windowId) {
        return jdbc.sql("SELECT booked_count FROM t_slot_windows WHERE id = :id")
                .param("id", windowId).query(Integer.class).single();
    }

    private long outboxCount() {
        return jdbc.sql("SELECT COUNT(*) FROM t_notification_outbox").query(Long.class).single();
    }

    private void seedClinicAndDoctor() {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, 'Clinic', 'pn-1', '+919800000000')")
                .param("id", CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr A')")
                .param("id", DOCTOR).param("c", CLINIC).update();
    }

    /** DDL mirroring migrations V2 + V5 + V7 + V8 (Flyway disabled in tests). */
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
                CREATE TABLE t_patient_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    phone_e164 VARCHAR(20) NOT NULL, full_name VARCHAR(150),
                    opted_out BOOLEAN NOT NULL DEFAULT FALSE,
                    CONSTRAINT uq_patient_clinic_phone UNIQUE (clinic_id, phone_e164))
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
                    CONSTRAINT chk_slot_window_status
                        CHECK (status IN ('AVAILABLE', 'BLOCKED', 'UNAVAILABLE', 'CANCELLED')),
                    CONSTRAINT chk_slot_window_availability
                        CHECK ((is_available = TRUE AND status = 'AVAILABLE')
                            OR (is_available = FALSE AND status <> 'AVAILABLE')))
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
        jdbc.sql("""
                CREATE TABLE t_doctor_unavailability (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    unavailable_date DATE NOT NULL, from_time TIME, to_time TIME,
                    kind VARCHAR(20) NOT NULL DEFAULT 'BREAK', reason_internal VARCHAR(500),
                    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT', created_by VARCHAR(100),
                    confirmed_by VARCHAR(100), confirmed_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_unavailability_kind CHECK (kind IN ('BREAK', 'LEAVE')),
                    CONSTRAINT chk_unavailability_status
                        CHECK (status IN ('DRAFT', 'CONFIRMED', 'NOTIFIED', 'CLOSED')),
                    CONSTRAINT chk_unavailability_time_range CHECK (
                        (from_time IS NULL AND to_time IS NULL)
                        OR (from_time IS NOT NULL AND to_time IS NOT NULL AND from_time < to_time)))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_notification_outbox (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    unavailability_id UUID NOT NULL, appointment_id UUID NOT NULL,
                    notice_kind VARCHAR(20) NOT NULL DEFAULT 'INITIAL',
                    idempotency_key VARCHAR(160) NOT NULL,
                    recipient_phone VARCHAR(20) NOT NULL, doctor_name VARCHAR(150) NOT NULL,
                    appointment_date DATE NOT NULL, window_start TIME NOT NULL, window_end TIME NOT NULL,
                    status VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
                    attempts INT NOT NULL DEFAULT 0,
                    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    claimed_at TIMESTAMP WITH TIME ZONE, sent_at TIMESTAMP WITH TIME ZONE,
                    last_error_code VARCHAR(50), last_error_message VARCHAR(1000),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT uq_notification_outbox_key UNIQUE (idempotency_key),
                    CONSTRAINT uq_notification_outbox_appointment_kind
                        UNIQUE (unavailability_id, appointment_id, notice_kind),
                    CONSTRAINT chk_notification_outbox_kind
                        CHECK (notice_kind IN ('INITIAL', 'REMINDER')),
                    CONSTRAINT chk_notification_outbox_status
                        CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED', 'SKIPPED')),
                    CONSTRAINT chk_notification_outbox_attempts CHECK (attempts >= 0))
                """).update();
        // Mirrors migration V9 (issue #24).
        jdbc.sql("""
                CREATE TABLE t_unavailability_audit_event (
                    id UUID PRIMARY KEY, seq BIGINT GENERATED ALWAYS AS IDENTITY,
                    clinic_id UUID NOT NULL, unavailability_id UUID NOT NULL,
                    event_type VARCHAR(40) NOT NULL, actor VARCHAR(100), appointment_id UUID,
                    affected_count INT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_unavailability_audit_event_type CHECK (event_type IN (
                        'CREATED', 'PREVIEWED', 'CONFIRMED', 'NOTIFICATIONS_ENQUEUED',
                        'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED')))
                """).update();

    }
}
