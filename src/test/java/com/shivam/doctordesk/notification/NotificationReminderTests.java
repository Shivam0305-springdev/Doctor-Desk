package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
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
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Entry;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUp;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.ReminderCandidate;
import com.shivam.doctordesk.notification.NotificationDispatcher.DispatchResult;
import com.shivam.doctordesk.notification.NotificationReminderService.ReminderResult;
import com.shivam.doctordesk.whatsapp.outbound.DoctorUnavailableTemplate;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #18 against H2 (PostgreSQL mode, DDL mirroring V2 + V5 + V7 + V8):
 * one configurable reminder for patients who have not responded, the
 * receptionist follow-up list for non-responders and failed deliveries,
 * and no auto-cancel or duplicate notice at any step. The template sender
 * is mocked — no real WhatsApp send happens in tests.
 */
class NotificationReminderTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);
    private static final Instant T0 = Instant.parse("2026-12-27T10:00:00Z");
    private static final long DELAY_SECONDS = 3 * 3600;

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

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
    private NotificationOutboxRepository outbox;
    private ClinicRepository clinics;
    private DoctorUnavailableTemplate template;
    private MutableClock clock;
    private AnnotationConfigApplicationContext context;
    private UnavailabilityService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:notification-reminder-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        outbox = new NotificationOutboxRepository(jdbc);
        clinics = new ClinicRepository(jdbc);
        template = mock(DoctorUnavailableTemplate.class);
        clock = new MutableClock();
        createSchema();
        seedClinicAndDoctor();
        service = startService(dataSource);
        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.sent());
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
        context.registerBean(UnavailabilityService.class, () -> new UnavailabilityService(
                new DoctorUnavailabilityRepository(jdbc), clinics,
                new UnavailabilityNotificationService(outbox, clock), new UnavailabilityAuditRepository(jdbc)));
        context.refresh();
        return context.getBean(UnavailabilityService.class);
    }

    private NotificationDispatcher dispatcher(int maxAttempts) {
        return new NotificationDispatcher(outbox, clinics, template,
                new NotificationDispatchProperties(true, 20, 1000, maxAttempts, 30, 1800, 300),
                clock, millis -> { });
    }

    private NotificationReminderService reminders() {
        return reminders(true, DELAY_SECONDS, 100);
    }

    private NotificationReminderService reminders(boolean enabled, long delaySeconds, int batchSize) {
        return new NotificationReminderService(outbox,
                new NotificationReminderProperties(enabled, delaySeconds, batchSize), clock);
    }

    /** Confirms a full-day unavailability; returns appointment ids in queue order. */
    private List<UUID> confirmWithPatients(boolean... optedOut) {
        UUID window = window();
        java.util.List<UUID> appointments = new java.util.ArrayList<>();
        for (int i = 0; i < optedOut.length; i++) {
            appointments.add(appointment(window, i + 1, optedOut[i]));
        }
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "internal only", "receptionist-1");
        Confirmation confirmation = service.confirm(CLINIC, preview.unavailability().id());
        assertThat(confirmation.enqueuedNotificationCount()).isEqualTo(optedOut.length);
        return appointments;
    }

    private UUID unavailabilityId() {
        return jdbc.sql("SELECT id FROM t_doctor_unavailability").query(UUID.class).single();
    }

    private List<Entry> entries() {
        return outbox.findByUnavailability(CLINIC, unavailabilityId(), null);
    }

    private AppointmentStatus statusOf(UUID appointmentId) {
        return AppointmentStatus.fromDb(jdbc.sql(
                        "SELECT status FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(String.class).single());
    }

    private void setAppointmentStatus(UUID appointmentId, AppointmentStatus status) {
        jdbc.sql("UPDATE t_appointment_master SET status = :s WHERE id = :id")
                .param("s", status.name()).param("id", appointmentId).update();
    }

    @Test
    void reminderIsScheduledOnceAfterTheConfiguredDelayAndNeverAutoCancels() {
        UUID appt = confirmWithPatients(false).get(0);
        assertThat(dispatcher(5).dispatchDue()).isEqualTo(new DispatchResult(1, 1, 0, 0, 0));

        // Inside the delay: no reminder, and not yet a non-responder.
        clock.advance(Duration.ofSeconds(DELAY_SECONDS - 1));
        assertThat(reminders().scheduleDueReminders()).isEqualTo(new ReminderResult(0, 0, 0));
        assertThat(reminders().followUps(CLINIC, null, 100)).isEmpty();
        assertThat(entries()).hasSize(1);

        // Delay reached with no response: exactly one reminder is enqueued,
        // under its own idempotency key, and the appointment stays booked
        // in the pending-decision state.
        clock.advance(Duration.ofSeconds(1));
        assertThat(reminders().scheduleDueReminders()).isEqualTo(new ReminderResult(1, 1, 0));
        List<Entry> entries = entries();
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).kind()).isEqualTo(NotificationOutboxRepository.Kind.INITIAL);
        assertThat(entries.get(0).status()).isEqualTo(NotificationOutboxRepository.Status.SENT);
        Entry reminder = entries.get(1);
        assertThat(reminder.kind()).isEqualTo(NotificationOutboxRepository.Kind.REMINDER);
        assertThat(reminder.status()).isEqualTo(NotificationOutboxRepository.Status.QUEUED);
        assertThat(reminder.idempotencyKey())
                .isEqualTo("unavail-reminder:" + unavailabilityId() + ":" + appt);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);

        // Retried scheduling enqueues no second reminder.
        assertThat(reminders().scheduleDueReminders()).isEqualTo(new ReminderResult(0, 0, 0));
        assertThat(entries()).hasSize(2);

        // The reminder dispatches through the same template path, once.
        assertThat(dispatcher(5).dispatchDue()).isEqualTo(new DispatchResult(1, 1, 0, 0, 0));
        verify(template, times(1)).send(any(), any(), any(UUID.class), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.eq(
                        "unavail-reminder:" + unavailabilityId() + ":" + appt));
        assertThat(dispatcher(5).dispatchDue().claimed()).isZero();
        verify(template, times(2)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());

        // No response after the reminder: still pending decision, and now
        // identifiable as a non-responder with full delivery context.
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        List<FollowUp> followUps = reminders().followUps(CLINIC, FollowUpReason.NON_RESPONDER, 100);
        assertThat(followUps).hasSize(1);
        FollowUp followUp = followUps.get(0);
        assertThat(followUp.reason()).isEqualTo(FollowUpReason.NON_RESPONDER);
        assertThat(followUp.appointmentId()).isEqualTo(appt);
        assertThat(followUp.appointmentStatus()).isEqualTo("RESCHEDULE_REQUIRED");
        assertThat(followUp.recipientPhone()).isEqualTo("+919800000001");
        assertThat(followUp.patientName()).isEqualTo("Patient 1");
        assertThat(followUp.doctorId()).isEqualTo(DOCTOR);
        assertThat(followUp.doctorName()).isEqualTo("Dr A");
        assertThat(followUp.appointmentDate()).isEqualTo(DATE);
        assertThat(followUp.windowStart()).isEqualTo(LocalTime.of(9, 0));
        assertThat(followUp.initialStatus()).isEqualTo(NotificationOutboxRepository.Status.SENT);
        assertThat(followUp.initialSentAt()).isEqualTo(T0);
        assertThat(followUp.reminderStatus()).isEqualTo(NotificationOutboxRepository.Status.SENT);
        assertThat(followUp.reminderAttempts()).isEqualTo(1);
        assertThat(followUp.reminderSentAt()).isEqualTo(T0.plusSeconds(DELAY_SECONDS));
        assertThat(reminders().followUps(CLINIC, FollowUpReason.FAILED_DELIVERY, 100)).isEmpty();
    }

    @Test
    void nonResponderIsTrackedEvenBeforeTheReminderIsScheduled() {
        UUID appt = confirmWithPatients(false).get(0);
        dispatcher(5).dispatchDue();
        jdbc.sql("UPDATE t_appointment_master SET queue_position = NULL WHERE id = :id")
                .param("id", appt).update();
        clock.advance(Duration.ofSeconds(DELAY_SECONDS + 60));

        // Reminder scheduling has not run (e.g. paused): the patient is
        // still tracked, with no reminder context yet.
        List<FollowUp> followUps = reminders(false, DELAY_SECONDS, 100).followUps(CLINIC, null, 100);
        assertThat(followUps).hasSize(1);
        assertThat(followUps.get(0).appointmentId()).isEqualTo(appt);
        assertThat(followUps.get(0).reminderStatus()).isNull();
        assertThat(followUps.get(0).reminderAttempts()).isNull();
        assertThat(followUps.get(0).reminderSentAt()).isNull();
        assertThat(followUps.get(0).queuePosition()).isNull();

        // Another clinic sees none of this clinic's follow-ups.
        assertThat(reminders().followUps(UUID.randomUUID(), null, 100)).isEmpty();
        assertThat(outbox.findReminderCandidates(T0, 0)).isEmpty();
    }

    @Test
    void decidedPatientsGetNoReminderAndDropOffTheFollowUpList() {
        List<UUID> appts = confirmWithPatients(false, false);
        dispatcher(5).dispatchDue();
        // Patient 1 cancelled from the notice; patient 2 has not responded.
        setAppointmentStatus(appts.get(0), AppointmentStatus.CANCELLED);
        clock.advance(Duration.ofSeconds(DELAY_SECONDS));

        assertThat(reminders().scheduleDueReminders()).isEqualTo(new ReminderResult(1, 1, 0));
        assertThat(entries()).extracting(Entry::appointmentId)
                .containsExactlyInAnyOrder(appts.get(0), appts.get(1), appts.get(1));
        List<FollowUp> followUps = reminders().followUps(CLINIC, null, 100);
        assertThat(followUps).extracting(FollowUp::appointmentId).containsExactly(appts.get(1));

        // Patient 2 reschedules (original cancelled by the swap) before the
        // reminder dispatches: the queued reminder is skipped, not sent as
        // a stale duplicate, and the follow-up list empties.
        setAppointmentStatus(appts.get(1), AppointmentStatus.CANCELLED);
        assertThat(dispatcher(5).dispatchDue()).isEqualTo(new DispatchResult(1, 0, 0, 0, 1));
        verify(template, times(2)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
        Entry reminder = entries().stream()
                .filter(e -> e.kind() == NotificationOutboxRepository.Kind.REMINDER)
                .findFirst().orElseThrow();
        assertThat(reminder.status()).isEqualTo(NotificationOutboxRepository.Status.SKIPPED);
        assertThat(reminder.lastErrorCode())
                .isEqualTo(NotificationDispatcher.APPOINTMENT_RESOLVED_ERROR_CODE);
        assertThat(reminders().followUps(CLINIC, null, 100)).isEmpty();
        assertThat(outbox.findFailed(CLINIC, 10)).isEmpty();
    }

    @Test
    void noticeQueuedBeforeThePatientDecidesIsSkippedNotSent() {
        UUID appt = confirmWithPatients(false).get(0);
        setAppointmentStatus(appt, AppointmentStatus.CANCELLED);

        assertThat(dispatcher(5).dispatchDue()).isEqualTo(new DispatchResult(1, 0, 0, 0, 1));
        verify(template, never()).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());
        assertThat(entries().get(0).status())
                .isEqualTo(NotificationOutboxRepository.Status.SKIPPED);
        clock.advance(Duration.ofDays(1));
        assertThat(reminders().scheduleDueReminders().candidates()).isZero();
        assertThat(reminders().followUps(CLINIC, null, 100)).isEmpty();
    }

    @Test
    void failedDeliveriesAreListedWithContextAndNotReminded() {
        // Patient 1 opted out before confirmation (initial FAILED);
        // patient 2 receives the notice, then opts out before the reminder.
        List<UUID> appts = confirmWithPatients(true, false);
        assertThat(dispatcher(5).dispatchDue()).isEqualTo(new DispatchResult(1, 1, 0, 0, 0));
        jdbc.sql("UPDATE t_patient_master SET opted_out = TRUE WHERE phone_e164 = '+919800000002'")
                .update();
        clock.advance(Duration.ofSeconds(DELAY_SECONDS));

        // Only patient 2 is a reminder candidate, and the reminder is
        // recorded undeliverable instead of messaged.
        assertThat(reminders().scheduleDueReminders()).isEqualTo(new ReminderResult(1, 1, 1));
        assertThat(dispatcher(5).dispatchDue().claimed()).isZero();
        verify(template, times(1)).send(any(), any(), any(UUID.class), any(), any(), any(), any(), any());

        List<FollowUp> followUps = reminders().followUps(CLINIC, null, 100);
        assertThat(followUps).hasSize(2);
        assertThat(followUps).allSatisfy(f -> {
            assertThat(f.reason()).isEqualTo(FollowUpReason.FAILED_DELIVERY);
            assertThat(f.appointmentStatus()).isEqualTo("RESCHEDULE_REQUIRED");
            assertThat(f.doctorName()).isEqualTo("Dr A");
            assertThat(f.appointmentDate()).isEqualTo(DATE);
        });
        FollowUp optedOutInitial = followUps.get(0);
        assertThat(optedOutInitial.appointmentId()).isEqualTo(appts.get(0));
        assertThat(optedOutInitial.recipientPhone()).isEqualTo("+919800000001");
        assertThat(optedOutInitial.initialStatus())
                .isEqualTo(NotificationOutboxRepository.Status.FAILED);
        assertThat(optedOutInitial.initialErrorCode())
                .isEqualTo(UnavailabilityNotificationService.OPTED_OUT_ERROR_CODE);
        assertThat(optedOutInitial.reminderStatus()).isNull();
        FollowUp optedOutReminder = followUps.get(1);
        assertThat(optedOutReminder.appointmentId()).isEqualTo(appts.get(1));
        assertThat(optedOutReminder.initialStatus())
                .isEqualTo(NotificationOutboxRepository.Status.SENT);
        assertThat(optedOutReminder.reminderStatus())
                .isEqualTo(NotificationOutboxRepository.Status.FAILED);
        assertThat(optedOutReminder.reminderErrorCode())
                .isEqualTo(UnavailabilityNotificationService.OPTED_OUT_ERROR_CODE);
        assertThat(reminders().followUps(CLINIC, FollowUpReason.NON_RESPONDER, 100)).isEmpty();
        assertThat(reminders().followUps(CLINIC, FollowUpReason.FAILED_DELIVERY, 100)).hasSize(2);
        // Neither appointment was auto-cancelled.
        assertThat(statusOf(appts.get(0))).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(appts.get(1))).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void reminderSendFailureRetriesWithBackoffThenFailsForFollowUp() {
        UUID appt = confirmWithPatients(false).get(0);
        dispatcher(5).dispatchDue();
        clock.advance(Duration.ofSeconds(DELAY_SECONDS));
        reminders().scheduleDueReminders();

        when(template.send(any(), any(), any(UUID.class), any(), any(), any(), any(), any()))
                .thenReturn(SendOutcome.failed("131026", "Undeliverable"));
        NotificationDispatcher dispatcher = dispatcher(2);
        assertThat(dispatcher.dispatchDue()).isEqualTo(new DispatchResult(1, 0, 1, 0, 0));
        // While the reminder is retrying the patient is a non-responder.
        List<FollowUp> retrying = reminders().followUps(CLINIC, null, 100);
        assertThat(retrying.get(0).reason()).isEqualTo(FollowUpReason.NON_RESPONDER);
        assertThat(retrying.get(0).reminderStatus())
                .isEqualTo(NotificationOutboxRepository.Status.QUEUED);
        assertThat(retrying.get(0).reminderErrorCode()).isEqualTo("131026");

        clock.advance(Duration.ofSeconds(30));
        assertThat(dispatcher.dispatchDue()).isEqualTo(new DispatchResult(1, 0, 0, 1, 0));
        List<FollowUp> followUps = reminders().followUps(CLINIC, null, 100);
        assertThat(followUps).hasSize(1);
        assertThat(followUps.get(0).reason()).isEqualTo(FollowUpReason.FAILED_DELIVERY);
        assertThat(followUps.get(0).appointmentId()).isEqualTo(appt);
        assertThat(followUps.get(0).reminderStatus())
                .isEqualTo(NotificationOutboxRepository.Status.FAILED);
        assertThat(followUps.get(0).reminderAttempts()).isEqualTo(2);
        assertThat(followUps.get(0).reminderErrorMessage()).isEqualTo("Undeliverable");
        // A failed reminder is never re-scheduled as a second reminder.
        assertThat(reminders().scheduleDueReminders().candidates()).isZero();
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void reminderScanIsBatchBoundedAndDuplicateEnqueueInsertsNothing() {
        confirmWithPatients(false, false);
        dispatcher(5).dispatchDue();
        clock.advance(Duration.ofSeconds(DELAY_SECONDS));

        NotificationReminderService oneAtATime = reminders(true, DELAY_SECONDS, 1);
        assertThat(oneAtATime.scheduleDueReminders()).isEqualTo(new ReminderResult(1, 1, 0));
        assertThat(oneAtATime.scheduleDueReminders()).isEqualTo(new ReminderResult(1, 1, 0));
        assertThat(oneAtATime.scheduleDueReminders()).isEqualTo(new ReminderResult(0, 0, 0));
        assertThat(entries()).hasSize(4);
        // Confirmation count still counts initial notices only.
        assertThat(outbox.countByUnavailability(CLINIC, unavailabilityId())).isEqualTo(2);

        // Direct duplicate reminder enqueue (lost race) inserts nothing.
        Entry reminder = entries().stream()
                .filter(e -> e.kind() == NotificationOutboxRepository.Kind.REMINDER)
                .findFirst().orElseThrow();
        ReminderCandidate duplicate = new ReminderCandidate(CLINIC, unavailabilityId(),
                reminder.appointmentId(), reminder.recipientPhone(), reminder.doctorName(),
                DATE, LocalTime.of(9, 0), LocalTime.of(10, 0), false, T0);
        assertThat(outbox.enqueueReminder(duplicate,
                NotificationOutboxRepository.Status.QUEUED, null, null, clock.instant())).isFalse();
        assertThat(entries()).hasSize(4);
    }

    @Test
    void pollRespectsEnabledFlagAndSurvivesFailures() {
        confirmWithPatients(false);
        dispatcher(5).dispatchDue();
        clock.advance(Duration.ofSeconds(DELAY_SECONDS));

        reminders(false, DELAY_SECONDS, 100).poll();
        assertThat(entries()).hasSize(1);
        reminders().poll();
        assertThat(entries()).hasSize(2);
        reminders().poll();
        assertThat(entries()).hasSize(2);

        NotificationOutboxRepository broken = mock(NotificationOutboxRepository.class);
        when(broken.findReminderCandidates(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new IllegalStateException("db down"));
        NotificationReminderService failing = new NotificationReminderService(broken,
                new NotificationReminderProperties(true, DELAY_SECONDS, 100), clock);
        failing.poll(); // must not throw: the schedule survives a bad poll
    }

    @Test
    void lostReminderRaceCountsAsNotEnqueued() {
        NotificationOutboxRepository racing = mock(NotificationOutboxRepository.class);
        ReminderCandidate deliverable = new ReminderCandidate(CLINIC, UUID.randomUUID(),
                UUID.randomUUID(), "+919800000001", "Dr A", DATE,
                LocalTime.of(9, 0), LocalTime.of(10, 0), false, T0);
        ReminderCandidate optedOut = new ReminderCandidate(CLINIC, UUID.randomUUID(),
                UUID.randomUUID(), "+919800000002", "Dr A", DATE,
                LocalTime.of(9, 0), LocalTime.of(10, 0), true, T0);
        when(racing.findReminderCandidates(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(deliverable, optedOut));
        when(racing.enqueueReminder(any(), any(), any(), any(), any())).thenReturn(false);
        NotificationReminderService service = new NotificationReminderService(racing,
                new NotificationReminderProperties(true, DELAY_SECONDS, 100), clock);

        assertThat(service.scheduleDueReminders()).isEqualTo(new ReminderResult(2, 0, 0));
    }

    @Test
    void propertiesAndFollowUpLimitValidate() {
        assertThat(new NotificationReminderProperties(true, DELAY_SECONDS, 100).delaySeconds())
                .isEqualTo(10800);
        assertThatThrownBy(() -> new NotificationReminderProperties(true, 0, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationReminderProperties(true, -1, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationReminderProperties(true, DELAY_SECONDS, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reminders().followUps(CLINIC, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reminders().followUps(CLINIC, null, 501))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(reminders().followUps(CLINIC, null, 500)).isEmpty();
        UUID unavailability = UUID.randomUUID();
        UUID appointment = UUID.randomUUID();
        assertThat(NotificationOutboxRepository.reminderIdempotencyKey(unavailability, appointment))
                .isEqualTo("unavail-reminder:" + unavailability + ":" + appointment);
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

    private UUID window() {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count)
                        VALUES (:id, :c, :d, :date, 'MORNING', :start, :end, 10, 1)
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR).param("date", DATE)
                .param("start", LocalTime.of(9, 0)).param("end", LocalTime.of(10, 0))
                .update();
        return id;
    }

    private UUID appointment(UUID windowId, int queuePosition, boolean optedOut) {
        UUID patientId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, full_name, opted_out) "
                        + "VALUES (:id, :c, :phone, :name, :opted)")
                .param("id", patientId).param("c", CLINIC)
                .param("phone", "+91980000000" + queuePosition)
                .param("name", "Patient " + queuePosition)
                .param("opted", optedOut).update();
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position, status)
                        VALUES (:id, :c, :d, :p, :w, :q, 'BOOKED_EXPECTED')
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR).param("p", patientId)
                .param("w", windowId).param("q", queuePosition)
                .update();
        return id;
    }
}
