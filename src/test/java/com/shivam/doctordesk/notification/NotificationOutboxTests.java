package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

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

import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.booking.UnavailabilityService;
import com.shivam.doctordesk.booking.UnavailabilityService.Confirmation;
import com.shivam.doctordesk.booking.UnavailabilityService.Preview;
import com.shivam.doctordesk.config.SchedulingConfig;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Entry;
import com.shivam.doctordesk.notification.NotificationDispatcher.DispatchResult;
import com.shivam.doctordesk.whatsapp.outbound.DoctorUnavailableTemplate;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #16 against H2 (PostgreSQL mode) with DDL mirroring migrations
 * V2 + V5 + V7 + V8: confirmation enqueues idempotent outbox notices and marks
 * the record NOTIFIED only after enqueue; the dispatcher drains the queue
 * in rate-limited batches, retries failures with backoff, and records
 * terminal failures for manual follow-up. The template sender is mocked —
 * no real WhatsApp send happens in tests.
 */
class NotificationOutboxTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);
    private static final Instant T0 = Instant.parse("2026-12-27T10:00:00Z");

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    /** Mutable clock so retry timing is asserted, not slept through. */
    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(T0);

        void advance(Duration duration) {
            now.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private JdbcClient jdbc;
    private DoctorUnavailabilityRepository unavailability;
    private NotificationOutboxRepository outbox;
    private ClinicRepository clinics;
    private DoctorUnavailableTemplate template;
    private MutableClock clock;
    private List<Long> sleeps;
    private AnnotationConfigApplicationContext context;
    private UnavailabilityService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:notification-outbox-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        unavailability = new DoctorUnavailabilityRepository(jdbc);
        outbox = new NotificationOutboxRepository(jdbc);
        clinics = new ClinicRepository(jdbc);
        template = mock(DoctorUnavailableTemplate.class);
        clock = new MutableClock();
        sleeps = new ArrayList<>();
        createSchema();
        seedClinicAndDoctor();
        service = startService(dataSource);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    private UnavailabilityService startService(DataSource dataSource) {
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(UnavailabilityService.class, () -> new UnavailabilityService(unavailability, clinics, new UnavailabilityNotificationService(outbox, clock), new UnavailabilityAuditRepository(jdbc)));
        context.refresh();
        return context.getBean(UnavailabilityService.class);
    }

    private NotificationDispatcher dispatcher(NotificationDispatchProperties properties) {
        return new NotificationDispatcher(outbox, clinics, template, properties, clock, sleeps::add);
    }

    private NotificationDispatchProperties properties(int batchSize, double sendsPerSecond, int maxAttempts) {
        return new NotificationDispatchProperties(true, batchSize, sendsPerSecond, maxAttempts, 30, 1800, 300);
    }

    /** Confirms a full-day unavailability affecting {@code patients} booked appointments. */
    private Confirmation confirmWithPatients(int patients) {
        UUID window = window(DATE, "MORNING", 9, 10);
        for (int i = 1; i <= patients; i++) {
            appointment(window, AppointmentStatus.BOOKED_EXPECTED, i, false);
        }
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "internal only", "receptionist-1");
        return service.confirm(CLINIC, preview.unavailability().id());
    }

    @Test
    void confirmEnqueuesOneNoticePerAffectedPatientAndMarksNotified() {
        UUID window = window(DATE, "MORNING", 9, 10);
        UUID booked = appointment(window, AppointmentStatus.BOOKED_EXPECTED, 1, false);
        UUID confirmed = appointment(window, AppointmentStatus.CONFIRMED, 2, false);
        UUID completed = appointment(window, AppointmentStatus.COMPLETED, 3, false);
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "family function", "receptionist-1");
        UUID id = preview.unavailability().id();

        // Preview alone enqueues nothing and sends nothing.
        assertThat(outbox.findByUnavailability(CLINIC, id, null)).isEmpty();

        Confirmation first = service.confirm(CLINIC, id);

        assertThat(first.unavailability().status()).isEqualTo(Status.NOTIFIED);
        assertThat(first.enqueuedNotificationCount()).isEqualTo(2);
        assertThat(first.newlyEnqueuedCount()).isEqualTo(2);
        List<Entry> entries = outbox.findByUnavailability(CLINIC, id, null);
        assertThat(entries).hasSize(2);
        assertThat(entries).extracting(Entry::appointmentId).containsExactlyInAnyOrder(booked, confirmed);
        assertThat(entries).extracting(Entry::idempotencyKey).containsExactlyInAnyOrder(
                "unavail:" + id + ":" + booked, "unavail:" + id + ":" + confirmed);
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.status()).isEqualTo(NotificationOutboxRepository.Status.QUEUED);
            assertThat(entry.attempts()).isZero();
            assertThat(entry.doctorName()).isEqualTo("Dr A");
            assertThat(entry.appointmentDate()).isEqualTo(DATE);
            assertThat(entry.windowStart()).isEqualTo(LocalTime.of(9, 0));
            assertThat(entry.windowEnd()).isEqualTo(LocalTime.of(10, 0));
        });
        assertThat(entries).extracting(Entry::appointmentId).doesNotContain(completed);

        // Retrying confirmation cannot enqueue the same notice twice.
        Confirmation repeat = service.confirm(CLINIC, id);
        assertThat(repeat.alreadyConfirmed()).isTrue();
        assertThat(repeat.newlyEnqueuedCount()).isZero();
        assertThat(repeat.enqueuedNotificationCount()).isEqualTo(2);
        assertThat(outbox.findByUnavailability(CLINIC, id, null)).hasSize(2);
        verify(template, never()).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
    }

    @Test
    void optedOutPatientIsRecordedUndeliverableInsteadOfMessaged() {
        UUID window = window(DATE, "MORNING", 9, 10);
        UUID optedOut = appointment(window, AppointmentStatus.BOOKED_EXPECTED, 1, true);
        appointment(window, AppointmentStatus.BOOKED_EXPECTED, 2, false);
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, null);

        Confirmation confirmation = service.confirm(CLINIC, preview.unavailability().id());

        assertThat(confirmation.enqueuedNotificationCount()).isEqualTo(2);
        List<Entry> failed = outbox.findFailed(CLINIC, 10);
        assertThat(failed).hasSize(1);
        assertThat(failed.get(0).appointmentId()).isEqualTo(optedOut);
        assertThat(failed.get(0).lastErrorCode())
                .isEqualTo(UnavailabilityNotificationService.OPTED_OUT_ERROR_CODE);

        // Dispatch sends only the deliverable notice.
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());
        DispatchResult result = dispatcher(properties(20, 1000, 5)).dispatchDue();
        assertThat(result.claimed()).isEqualTo(1);
        assertThat(result.sent()).isEqualTo(1);
    }

    @Test
    void legacyConfirmedRecordIsHealedByRetriedConfirmation() {
        UUID window = window(DATE, "MORNING", 9, 10);
        UUID appt = appointment(window, AppointmentStatus.RESCHEDULE_REQUIRED, 1, false);
        var draft = unavailability.insert(CLINIC, DOCTOR, DATE, null, null, Kind.LEAVE, null, null);
        unavailability.updateStatus(CLINIC, draft.id(), Status.CONFIRMED);

        Confirmation confirmation = service.confirm(CLINIC, draft.id());

        assertThat(confirmation.alreadyConfirmed()).isTrue();
        assertThat(confirmation.unavailability().status()).isEqualTo(Status.NOTIFIED);
        assertThat(confirmation.newlyEnqueuedCount()).isEqualTo(1);
        assertThat(outbox.findByUnavailability(CLINIC, draft.id(), null))
                .extracting(Entry::appointmentId).containsExactly(appt);
    }

    @Test
    void dispatchSendsQueuedNoticesOnceAndPersistsOutcome() {
        Confirmation confirmation = confirmWithPatients(2);
        UUID id = confirmation.unavailability().id();
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());

        DispatchResult result = dispatcher(properties(20, 1000, 5)).dispatchDue();

        assertThat(result).isEqualTo(new DispatchResult(2, 2, 0, 0, 0));
        List<Entry> entries = outbox.findByUnavailability(CLINIC, id, null);
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.status()).isEqualTo(NotificationOutboxRepository.Status.SENT);
            assertThat(entry.attempts()).isEqualTo(1);
            assertThat(entry.sentAt()).isEqualTo(T0);
        });
        // The idempotency key travels with the send.
        verify(template, times(2)).send(any(), eq("+919800000001"), any(UUID.class), eq("Dr A"),
                eq(DATE), eq(LocalTime.of(9, 0)), eq(LocalTime.of(10, 0)),
                org.mockito.ArgumentMatchers.startsWith("unavail:" + id + ":"));

        // Retrying dispatch cannot send the same notice twice.
        DispatchResult again = dispatcher(properties(20, 1000, 5)).dispatchDue();
        assertThat(again.claimed()).isZero();
        verify(template, times(2)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
    }

    @Test
    void alreadyRecordedOutcomeCountsAsSentWithoutResending() {
        Confirmation confirmation = confirmWithPatients(1);
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.alreadyRecorded());

        DispatchResult result = dispatcher(properties(20, 1000, 5)).dispatchDue();

        assertThat(result.sent()).isEqualTo(1);
        assertThat(outbox.findByUnavailability(CLINIC, confirmation.unavailability().id(), null).get(0)
                .status()).isEqualTo(NotificationOutboxRepository.Status.SENT);
    }

    @Test
    void failedDispatchRetriesWithBackoffThenRecordsTerminalFailure() {
        Confirmation confirmation = confirmWithPatients(1);
        UUID id = confirmation.unavailability().id();
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.failed("131026", "Undeliverable"));
        NotificationDispatcher dispatcher = dispatcher(properties(20, 1000, 3));

        DispatchResult first = dispatcher.dispatchDue();
        assertThat(first).isEqualTo(new DispatchResult(1, 0, 1, 0, 0));
        Entry entry = outbox.findByUnavailability(CLINIC, id, null).get(0);
        assertThat(entry.status()).isEqualTo(NotificationOutboxRepository.Status.QUEUED);
        assertThat(entry.attempts()).isEqualTo(1);
        assertThat(entry.nextAttemptAt()).isEqualTo(T0.plusSeconds(30));
        assertThat(entry.lastErrorCode()).isEqualTo("131026");
        assertThat(entry.lastErrorMessage()).isEqualTo("Undeliverable");

        // Not due yet: no claim, no send.
        assertThat(dispatcher.dispatchDue().claimed()).isZero();

        clock.advance(Duration.ofSeconds(30));
        assertThat(dispatcher.dispatchDue().retryScheduled()).isEqualTo(1);
        entry = outbox.findByUnavailability(CLINIC, id, null).get(0);
        assertThat(entry.attempts()).isEqualTo(2);
        assertThat(entry.nextAttemptAt()).isEqualTo(T0.plusSeconds(30 + 60));

        clock.advance(Duration.ofSeconds(60));
        DispatchResult third = dispatcher.dispatchDue();
        assertThat(third).isEqualTo(new DispatchResult(1, 0, 0, 1, 0));
        entry = outbox.findByUnavailability(CLINIC, id, null).get(0);
        assertThat(entry.status()).isEqualTo(NotificationOutboxRepository.Status.FAILED);
        assertThat(entry.attempts()).isEqualTo(3);

        // Terminal failure is queryable for manual follow-up and never retried.
        assertThat(outbox.findFailed(CLINIC, 10)).extracting(Entry::id).containsExactly(entry.id());
        assertThat(outbox.findByUnavailability(CLINIC, id,
                NotificationOutboxRepository.Status.FAILED)).hasSize(1);
        clock.advance(Duration.ofDays(1));
        assertThat(dispatcher.dispatchDue().claimed()).isZero();
        verify(template, times(3)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
    }

    @Test
    void dispatchIsBatchCappedAndPacedBySendRate() {
        confirmWithPatients(3);
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());
        // Batch of 2 at 2 sends/second: one 500 ms pause between the two sends.
        NotificationDispatcher dispatcher = dispatcher(properties(2, 2, 5));

        DispatchResult first = dispatcher.dispatchDue();
        assertThat(first.claimed()).isEqualTo(2);
        assertThat(first.sent()).isEqualTo(2);
        assertThat(sleeps).containsExactly(500L);

        DispatchResult second = dispatcher.dispatchDue();
        assertThat(second.claimed()).isEqualTo(1);
        assertThat(sleeps).containsExactly(500L);
    }

    @Test
    void staleClaimIsReclaimedButFreshClaimIsNot() {
        Confirmation confirmation = confirmWithPatients(2);
        UUID id = confirmation.unavailability().id();
        List<Entry> entries = outbox.findByUnavailability(CLINIC, id, null);
        // Simulate a crashed dispatcher (stale SENDING) and a live one (fresh).
        jdbc.sql("UPDATE t_notification_outbox SET status = 'SENDING', claimed_at = :at WHERE id = :id")
                .param("at", java.sql.Timestamp.from(T0.minusSeconds(3600)))
                .param("id", entries.get(0).id()).update();
        jdbc.sql("UPDATE t_notification_outbox SET status = 'SENDING', claimed_at = :at WHERE id = :id")
                .param("at", java.sql.Timestamp.from(T0))
                .param("id", entries.get(1).id()).update();
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());

        DispatchResult result = dispatcher(properties(20, 1000, 5)).dispatchDue();

        assertThat(result.claimed()).isEqualTo(1);
        assertThat(outbox.findById(entries.get(0).id()).get().status())
                .isEqualTo(NotificationOutboxRepository.Status.SENT);
        assertThat(outbox.findById(entries.get(1).id()).get().status())
                .isEqualTo(NotificationOutboxRepository.Status.SENDING);
    }

    @Test
    void claimIsAtomicSoSecondDispatcherGetsNothing() {
        confirmWithPatients(2);
        List<Entry> first = outbox.claimDue(T0, T0.minusSeconds(300), 20);
        List<Entry> second = outbox.claimDue(T0, T0.minusSeconds(300), 20);
        assertThat(first).hasSize(2);
        assertThat(second).isEmpty();
        assertThat(outbox.claimDue(T0, T0.minusSeconds(300), 0)).isEmpty();
    }

    @Test
    void inactiveClinicNoticeFailsTerminallyWithoutSend() {
        Confirmation confirmation = confirmWithPatients(1);
        jdbc.sql("UPDATE t_clinic_master SET is_active = FALSE WHERE id = :id")
                .param("id", CLINIC).update();

        DispatchResult result = dispatcher(properties(20, 1000, 5)).dispatchDue();

        assertThat(result.failed()).isEqualTo(1);
        Entry entry = outbox.findByUnavailability(CLINIC, confirmation.unavailability().id(), null).get(0);
        assertThat(entry.status()).isEqualTo(NotificationOutboxRepository.Status.FAILED);
        assertThat(entry.lastErrorCode()).isEqualTo(NotificationDispatcher.CLINIC_INACTIVE_ERROR_CODE);
        verify(template, never()).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
    }

    @Test
    void dispatchExceptionIsRecordedAsRetryableFailure() {
        Confirmation confirmation = confirmWithPatients(1);
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));

        DispatchResult result = dispatcher(properties(20, 1000, 5)).dispatchDue();

        assertThat(result.retryScheduled()).isEqualTo(1);
        Entry entry = outbox.findByUnavailability(CLINIC, confirmation.unavailability().id(), null).get(0);
        assertThat(entry.lastErrorCode()).isEqualTo("DISPATCH_ERROR");
        assertThat(entry.status()).isEqualTo(NotificationOutboxRepository.Status.QUEUED);
    }

    @Test
    void pollRespectsEnabledFlagAndSurvivesFailures() {
        confirmWithPatients(1);
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());
        NotificationDispatchProperties disabled =
                new NotificationDispatchProperties(false, 20, 5, 5, 30, 1800, 300);
        dispatcher(disabled).poll();
        verify(template, never()).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());

        dispatcher(properties(20, 1000, 5)).poll();
        verify(template, times(1)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());

        NotificationOutboxRepository broken = mock(NotificationOutboxRepository.class);
        when(broken.claimDue(any(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new IllegalStateException("db down"));
        NotificationDispatcher failing = new NotificationDispatcher(
                broken, clinics, template, properties(20, 5, 5), clock, sleeps::add);
        failing.poll(); // must not throw: the schedule survives a bad poll
    }

    @Test
    void propertiesValidateAndBackoffCaps() {
        NotificationDispatchProperties props = properties(20, 5, 5);
        assertThat(props.sendIntervalMillis()).isEqualTo(200);
        assertThat(props.retryDelaySeconds(1)).isEqualTo(30);
        assertThat(props.retryDelaySeconds(2)).isEqualTo(60);
        assertThat(props.retryDelaySeconds(3)).isEqualTo(120);
        assertThat(props.retryDelaySeconds(20)).isEqualTo(1800);
        assertThat(new SchedulingConfig().clock()).isNotNull();

        assertThatThrownBy(() -> new NotificationDispatchProperties(true, 0, 5, 5, 30, 1800, 300))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationDispatchProperties(true, 20, 0, 5, 30, 1800, 300))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationDispatchProperties(true, 20, 5, 0, 30, 1800, 300))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationDispatchProperties(true, 20, 5, 5, 60, 30, 300))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationDispatchProperties(true, 20, 5, 5, 30, 1800, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- schema / seed helpers (DDL mirrors migrations V2 + V5 + V7 + V8) ----------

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
                    opted_out BOOLEAN NOT NULL DEFAULT FALSE)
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
                    CONSTRAINT chk_unavailability_status
                        CHECK (status IN ('DRAFT', 'CONFIRMED', 'NOTIFIED', 'CLOSED')),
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
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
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

    private void seedClinicAndDoctor() {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, 'Clinic', 'pn-1', '+919800000000')")
                .param("id", CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name) VALUES (:id, :c, 'Dr A')")
                .param("id", DOCTOR).param("c", CLINIC).update();
    }

    private UUID window(LocalDate date, String code, int startHour, int endHour) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count)
                        VALUES (:id, :c, :d, :date, :code, :start, :end, 10, 1)
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR).param("date", date)
                .param("code", code).param("start", LocalTime.of(startHour, 0))
                .param("end", LocalTime.of(endHour, 0))
                .update();
        return id;
    }

    private UUID appointment(UUID windowId, AppointmentStatus status, int queuePosition, boolean optedOut) {
        UUID patientId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, opted_out) "
                        + "VALUES (:id, :c, '+919800000001', :opted)")
                .param("id", patientId).param("c", CLINIC).param("opted", optedOut).update();
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position, status)
                        VALUES (:id, :c, :d, :p, :w, :q, :s)
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR).param("p", patientId)
                .param("w", windowId).param("q", queuePosition).param("s", status.name())
                .update();
        return id;
    }
}
