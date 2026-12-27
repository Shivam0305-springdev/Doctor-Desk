package com.shivam.doctordesk.portal;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.booking.ScheduleGenerationService;
import com.shivam.doctordesk.booking.ScheduleGenerationService.GenerationSummary;
import com.shivam.doctordesk.booking.UnavailabilityService;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUp;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.notification.NotificationReminderService;
import com.shivam.doctordesk.notification.UnavailabilityNotificationService;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.Command;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.RevocationView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.UnavailabilityView;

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
 * Portal doctor unavailability against H2 (PostgreSQL mode), issue
 * #36, wired through a real transaction manager with the real #13
 * workflow services: dry-run impact preview (partial overlap, zero
 * bookings), draft-then-confirm and confirm-immediately patient
 * notification, audit who/when/reason/notified, non-responder list,
 * revoke restoring future windows only, and tenant/role guards
 * (doctor own only, reception/admin any, other clinic 404). The
 * reminder follow-up query and slot regeneration are mocked; their
 * own suites cover them. Clinic-local now is fixed at
 * 2026-12-28 10:00 Asia/Kolkata.
 */
class PortalUnavailabilityServiceTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID OTHER_DOCTOR = UUID.randomUUID();
    private static final UUID INACTIVE_DOCTOR = UUID.randomUUID();
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 28);
    private static final LocalDate FUTURE = TODAY.plusDays(1);
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-12-28T04:30:00Z"), ZoneOffset.UTC); // 10:00 IST

    private static final ClinicPrincipal RECEPTION = new ClinicPrincipal(
            UUID.randomUUID(), CLINIC, ClinicRole.RECEPTION, null, "Ritu Reception", null);
    private static final ClinicPrincipal ADMIN = new ClinicPrincipal(
            UUID.randomUUID(), CLINIC, ClinicRole.ADMIN, null, "Asha Admin", null);
    private static final ClinicPrincipal DOCTOR_USER = new ClinicPrincipal(
            UUID.randomUUID(), CLINIC, ClinicRole.DOCTOR, DOCTOR, "Dr A", null);
    private static final ClinicPrincipal OTHER_CLINIC_RECEPTION = new ClinicPrincipal(
            UUID.randomUUID(), OTHER_CLINIC, ClinicRole.RECEPTION, null, "Other", null);

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcClient jdbc;
    private NotificationReminderService reminders;
    private ScheduleGenerationService generation;
    private AnnotationConfigApplicationContext context;
    private PortalUnavailabilityService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:portal-unavailability-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        clinic(CLINIC, "City Clinic");
        clinic(OTHER_CLINIC, "Other Clinic");
        doctor(DOCTOR, CLINIC, "Dr A", true);
        doctor(OTHER_DOCTOR, CLINIC, "Dr B", true);
        doctor(INACTIVE_DOCTOR, CLINIC, "Dr Gone", false);

        reminders = mock(NotificationReminderService.class);
        generation = mock(ScheduleGenerationService.class);
        when(generation.horizonDays()).thenReturn(14);
        when(generation.generateDoctor(any(), eq(DOCTOR)))
                .thenReturn(new GenerationSummary(1, 1, 2, 0, 0, 0, 0, 3, 0, 5));

        DoctorUnavailabilityRepository records = new DoctorUnavailabilityRepository(jdbc);
        ClinicRepository clinics = new ClinicRepository(jdbc);
        UnavailabilityService workflow = new UnavailabilityService(records, clinics,
                new UnavailabilityNotificationService(
                        new NotificationOutboxRepository(jdbc), CLOCK),
                new UnavailabilityAuditRepository(jdbc));
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(UnavailabilityService.class, () -> workflow);
        context.registerBean(PortalUnavailabilityService.class,
                () -> new PortalUnavailabilityService(workflow, records,
                        new PortalScheduleRepository(jdbc), clinics,
                        new UnavailabilityAuditRepository(jdbc), reminders, generation, CLOCK));
        context.refresh();
        service = context.getBean(PortalUnavailabilityService.class);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    // ---------- impact preview ----------

    @Test
    void previewImpactPartialOverlapIsDryRunAndZeroBookingsIsClean() {
        UUID early = window(DOCTOR, FUTURE, "W0910", 9, 10);
        UUID mid = window(DOCTOR, FUTURE, "W1011", 10, 11);
        UUID late = window(DOCTOR, FUTURE, "W1112", 11, 12);
        appointment(early, "BOOKED_EXPECTED", 1, "Early Patient");
        UUID midAppt = appointment(mid, "CONFIRMED", 1, "Mid Patient");
        appointment(late, "CANCELLED", 1, "Cancelled Patient");

        var impact = service.previewImpact(RECEPTION, DOCTOR, new Command(FUTURE,
                LocalTime.of(10, 30), LocalTime.of(12, 0), null, null, "dentist", null));

        assertThat(impact.fullDay()).isFalse();
        assertThat(impact.kind()).isEqualTo(Kind.BREAK);
        assertThat(impact.affectedWindowCount()).isEqualTo(2);
        assertThat(impact.affectedWindows()).extracting(w -> w.id()).containsExactly(mid, late);
        assertThat(impact.affectedPatientCount()).isEqualTo(1);
        assertThat(impact.affectedAppointments()).extracting(a -> a.appointmentId())
                .containsExactly(midAppt);
        assertThat(impact.affectedAppointments().get(0).patientName()).isEqualTo("Mid Patient");
        // Dry run: no record, windows still bookable, appointment untouched.
        assertThat(count("t_doctor_unavailability")).isZero();
        assertThat(windowStatus(mid)).isEqualTo("AVAILABLE");
        assertThat(appointmentStatus(midAppt)).isEqualTo("CONFIRMED");

        var zero = service.previewImpact(ADMIN, DOCTOR,
                new Command(FUTURE.plusDays(5), null, null, true, null, null, null));
        assertThat(zero.fullDay()).isTrue();
        assertThat(zero.kind()).isEqualTo(Kind.LEAVE);
        assertThat(zero.affectedWindowCount()).isZero();
        assertThat(zero.affectedPatientCount()).isZero();
        assertThat(zero.warnings()).containsExactly("No booked appointments are affected.");
    }

    // ---------- create / confirm / audit / non-responders ----------

    @Test
    void createDraftThenConfirmNotifiesAuditsAndListsNonResponders() {
        UUID morning = window(DOCTOR, FUTURE, "MORNING", 9, 10);
        UUID late = window(DOCTOR, FUTURE, "LATE", 11, 12);
        UUID first = appointment(morning, "BOOKED_EXPECTED", 1, "First Patient");
        UUID second = appointment(late, "CONFIRMED", 1, "Second Patient");

        UnavailabilityView draft = service.create(RECEPTION, DOCTOR,
                new Command(FUTURE, null, null, null, null, " family function ", false));

        assertThat(draft.status()).isEqualTo(Status.DRAFT);
        assertThat(draft.fullDay()).isTrue();
        assertThat(draft.kind()).isEqualTo(Kind.LEAVE);
        assertThat(draft.reason()).isEqualTo("family function");
        assertThat(draft.createdBy()).isEqualTo("Ritu Reception");
        assertThat(draft.affectedWindowCount()).isEqualTo(2);
        assertThat(draft.affectedPatientCount()).isEqualTo(2);
        assertThat(draft.newlyBlockedWindowCount()).isEqualTo(2);
        assertThat(draft.newlyMarkedAppointmentCount()).isEqualTo(2);
        assertThat(draft.confirmed()).isFalse();
        assertThat(windowStatus(morning)).isEqualTo("BLOCKED");
        assertThat(appointmentStatus(first)).isEqualTo("RESCHEDULE_REQUIRED");
        assertThat(count("t_notification_outbox")).isZero();

        UnavailabilityView confirmed = service.confirm(RECEPTION, DOCTOR, draft.id());
        assertThat(confirmed.status()).isEqualTo(Status.NOTIFIED);
        assertThat(confirmed.alreadyConfirmed()).isFalse();
        assertThat(confirmed.enqueuedNotificationCount()).isEqualTo(2);
        assertThat(confirmed.newlyEnqueuedCount()).isEqualTo(2);
        assertThat(count("t_notification_outbox")).isEqualTo(2);

        UnavailabilityView repeat = service.confirm(ADMIN, DOCTOR, draft.id());
        assertThat(repeat.alreadyConfirmed()).isTrue();
        assertThat(repeat.newlyEnqueuedCount()).isZero();
        assertThat(count("t_notification_outbox")).isEqualTo(2);

        var audit = service.audit(RECEPTION, DOCTOR, draft.id());
        assertThat(audit.reason()).isEqualTo("family function");
        assertThat(audit.createdBy()).isEqualTo("Ritu Reception");
        assertThat(audit.confirmedBy()).isEqualTo("Ritu Reception");
        assertThat(audit.confirmedAt()).isNotNull();
        assertThat(audit.patientsNotified()).isEqualTo(2);
        assertThat(audit.patientsAwaitingResponse()).isEqualTo(2);
        assertThat(audit.events()).extracting(e -> e.eventType().name())
                .containsExactly("CREATED", "CONFIRMED", "NOTIFICATIONS_ENQUEUED");

        FollowUp mine = followUp(draft.id(), first, "First Patient");
        FollowUp otherRecord = followUp(UUID.randomUUID(), second, "Second Patient");
        when(reminders.followUps(eq(CLINIC), eq(FollowUpReason.NON_RESPONDER),
                eq(NotificationReminderService.MAX_FOLLOW_UP_LIMIT)))
                .thenReturn(List.of(mine, otherRecord));
        var nonResponders = service.nonResponders(RECEPTION, DOCTOR, draft.id(),
                FollowUpReason.NON_RESPONDER, 10);
        assertThat(nonResponders).hasSize(1);
        assertThat(nonResponders.get(0).appointmentId()).isEqualTo(first);
        assertThat(nonResponders.get(0).patientName()).isEqualTo("First Patient");
        assertThatThrownBy(() -> service.nonResponders(RECEPTION, DOCTOR, draft.id(), null, 0))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void createWithConfirmImmediatePartialTodayAndZeroBookings() {
        UUID mid = window(DOCTOR, TODAY, "W1011", 10, 11);
        UUID appt = appointment(mid, "BOOKED_EXPECTED", 1, "Today Patient");

        UnavailabilityView created = service.create(DOCTOR_USER, DOCTOR, new Command(TODAY,
                LocalTime.of(10, 30), LocalTime.of(12, 0), null, null, "emergency", true));

        assertThat(created.status()).isEqualTo(Status.NOTIFIED);
        assertThat(created.kind()).isEqualTo(Kind.BREAK);
        assertThat(created.createdBy()).isEqualTo("Dr A");
        assertThat(created.enqueuedNotificationCount()).isEqualTo(1);
        assertThat(appointmentStatus(appt)).isEqualTo("RESCHEDULE_REQUIRED");

        UnavailabilityView zero = service.create(RECEPTION, DOCTOR,
                new Command(FUTURE.plusDays(3), null, null, null, Kind.LEAVE, null, true));
        assertThat(zero.status()).isEqualTo(Status.NOTIFIED);
        assertThat(zero.affectedPatientCount()).isZero();
        assertThat(zero.enqueuedNotificationCount()).isZero();
    }

    @Test
    void listGetAndPreviewExistingRecords() {
        window(DOCTOR, FUTURE, "MORNING", 9, 10);
        UnavailabilityView first = service.create(RECEPTION, DOCTOR,
                new Command(FUTURE, null, null, null, null, null, false));
        UnavailabilityView later = service.create(RECEPTION, DOCTOR,
                new Command(FUTURE.plusDays(2), LocalTime.of(11, 0), LocalTime.of(12, 0),
                        null, null, null, true));

        assertThat(service.list(RECEPTION, DOCTOR, null, null, null))
                .extracting(UnavailabilityView::id)
                .containsExactly(first.id(), later.id());
        assertThat(service.list(RECEPTION, DOCTOR, FUTURE.plusDays(1), null, null))
                .extracting(UnavailabilityView::id).containsExactly(later.id());
        assertThat(service.list(RECEPTION, DOCTOR, null, FUTURE, Status.DRAFT))
                .extracting(UnavailabilityView::id).containsExactly(first.id());
        assertThat(service.list(DOCTOR_USER, DOCTOR, null, null, null)).hasSize(2);
        assertThatThrownBy(() -> service.list(RECEPTION, DOCTOR, FUTURE, TODAY, null))
                .isInstanceOf(PortalException.class);

        UnavailabilityView got = service.get(RECEPTION, DOCTOR, first.id());
        assertThat(got.affectedWindowCount()).isEqualTo(1);

        UnavailabilityView previewed = service.preview(RECEPTION, DOCTOR, first.id());
        assertThat(previewed.status()).isEqualTo(Status.DRAFT);
        assertThat(previewed.newlyBlockedWindowCount()).isZero();
        UnavailabilityView notifiedPreview = service.preview(RECEPTION, DOCTOR, later.id());
        assertThat(notifiedPreview.status()).isEqualTo(Status.NOTIFIED);
        assertThat(notifiedPreview.confirmed()).isTrue();
    }

    // ---------- revoke ----------

    @Test
    void revokeFutureDraftRestoresAndRegeneratesSkippedWindows() {
        UUID morning = window(DOCTOR, FUTURE, "MORNING", 9, 10);
        UUID appt = appointment(morning, "CONFIRMED", 1, "Future Patient");
        UnavailabilityView draft = service.create(RECEPTION, DOCTOR,
                new Command(FUTURE, null, null, null, null, "leave", false));

        RevocationView revoked = service.revoke(RECEPTION, DOCTOR, draft.id());

        assertThat(revoked.revoked()).isTrue();
        assertThat(revoked.alreadyRevoked()).isFalse();
        assertThat(revoked.unavailability().status()).isEqualTo(Status.CLOSED);
        assertThat(revoked.restoredWindowCount()).isEqualTo(1);
        assertThat(revoked.restoredAppointmentCount()).isEqualTo(1);
        assertThat(revoked.patientsNotified()).isFalse();
        assertThat(revoked.generation()).isNotNull();
        assertThat(revoked.generation().created()).isEqualTo(2);
        assertThat(windowStatus(morning)).isEqualTo("AVAILABLE");
        assertThat(appointmentStatus(appt)).isEqualTo("BOOKED_EXPECTED");
        verify(generation, times(1)).generateDoctor(any(), eq(DOCTOR));

        RevocationView repeat = service.revoke(RECEPTION, DOCTOR, draft.id());
        assertThat(repeat.alreadyRevoked()).isTrue();
        assertThat(repeat.generation()).isNull();
        verify(generation, times(1)).generateDoctor(any(), eq(DOCTOR));

        // Confirming a revoked record is a state conflict.
        assertThatThrownBy(() -> service.confirm(RECEPTION, DOCTOR, draft.id()))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.CONFLICT);
        var audit = service.audit(RECEPTION, DOCTOR, draft.id());
        assertThat(audit.events()).extracting(e -> e.eventType().name())
                .containsExactly("CREATED", "REVOKED");
    }

    @Test
    void revokeTodayNotifiedRestoresFutureWindowsOnly() {
        UUID past = window(DOCTOR, TODAY, "W0910", 9, 10);
        UUID current = window(DOCTOR, TODAY, "W1011", 10, 11);
        UUID later = window(DOCTOR, TODAY, "W1112", 11, 12);
        UUID pastAppt = appointment(past, "BOOKED_EXPECTED", 1, "Past Patient");
        UUID laterAppt = appointment(later, "BOOKED_EXPECTED", 1, "Later Patient");
        UnavailabilityView created = service.create(RECEPTION, DOCTOR,
                new Command(TODAY, null, null, null, null, "emergency", true));

        RevocationView revoked = service.revoke(ADMIN, DOCTOR, created.id());

        // 09:00-10:00 already ended at clinic-local 10:00: stays blocked.
        assertThat(revoked.restoredWindowCount()).isEqualTo(2);
        assertThat(revoked.restoredAppointmentCount()).isZero();
        assertThat(revoked.patientsNotified()).isTrue();
        assertThat(revoked.generation()).isNull();
        assertThat(windowStatus(past)).isEqualTo("BLOCKED");
        assertThat(windowStatus(current)).isEqualTo("AVAILABLE");
        assertThat(windowStatus(later)).isEqualTo("AVAILABLE");
        // Notified patients keep their reschedule/cancel decision.
        assertThat(appointmentStatus(pastAppt)).isEqualTo("RESCHEDULE_REQUIRED");
        assertThat(appointmentStatus(laterAppt)).isEqualTo("RESCHEDULE_REQUIRED");
        verify(generation, never()).generateDoctor(any(), any());
    }

    @Test
    void revokePastRecordIsConflict() {
        UUID pastId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_doctor_unavailability (id, clinic_id, doctor_id, "
                        + "unavailable_date, kind, status) VALUES (:id, :c, :d, :date, 'LEAVE', 'DRAFT')")
                .param("id", pastId).param("c", CLINIC).param("d", DOCTOR)
                .param("date", TODAY.minusDays(1)).update();

        assertThatThrownBy(() -> service.revoke(RECEPTION, DOCTOR, pastId))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    // ---------- roles / tenant / validation ----------

    @Test
    void doctorOwnOnlyReceptionAnyOtherClinicNotFound() {
        UnavailabilityView own = service.create(DOCTOR_USER, DOCTOR,
                new Command(FUTURE, null, null, null, null, null, false));
        UnavailabilityView colleagues = service.create(RECEPTION, OTHER_DOCTOR,
                new Command(FUTURE, null, null, null, null, null, false));

        // Doctor touching a colleague: 403 on every verb.
        assertThatThrownBy(() -> service.list(DOCTOR_USER, OTHER_DOCTOR, null, null, null))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThatThrownBy(() -> service.create(DOCTOR_USER, OTHER_DOCTOR,
                new Command(FUTURE, null, null, null, null, null, false)))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.get(DOCTOR_USER, OTHER_DOCTOR, colleagues.id()))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.revoke(DOCTOR_USER, OTHER_DOCTOR, colleagues.id()))
                .isInstanceOf(AuthException.class);

        // Record id under the wrong doctor, and another clinic's doctor: 404.
        assertThatThrownBy(() -> service.get(RECEPTION, DOCTOR, colleagues.id()))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThatThrownBy(() -> service.list(OTHER_CLINIC_RECEPTION, DOCTOR, null, null, null))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThatThrownBy(() -> service.get(OTHER_CLINIC_RECEPTION, DOCTOR, own.id()))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.get(RECEPTION, DOCTOR, UUID.randomUUID()))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.list(RECEPTION, UUID.randomUUID(), null, null, null))
                .isInstanceOf(PortalException.class);

        // Reception/admin manage any doctor of the clinic.
        assertThat(service.list(ADMIN, OTHER_DOCTOR, null, null, null)).hasSize(1);
        assertThat(service.get(RECEPTION, OTHER_DOCTOR, colleagues.id()).id())
                .isEqualTo(colleagues.id());
    }

    @Test
    void validationRejectsPastEndedMalformedAndInactive() {
        assertBadRequest(new Command(null, null, null, null, null, null, null));
        assertBadRequest(new Command(TODAY.minusDays(1), null, null, null, null, null, null));
        assertBadRequest(new Command(TODAY, LocalTime.of(8, 0), LocalTime.of(9, 0),
                null, null, null, null));
        assertBadRequest(new Command(FUTURE, LocalTime.of(11, 0), null, null, null, null, null));
        assertBadRequest(new Command(FUTURE, LocalTime.of(12, 0), LocalTime.of(11, 0),
                null, null, null, null));
        assertBadRequest(new Command(FUTURE, LocalTime.of(11, 0), LocalTime.of(12, 0),
                true, null, null, null));
        assertBadRequest(new Command(FUTURE, null, null, null, null, "x".repeat(1001), null));
        assertThatThrownBy(() -> service.create(RECEPTION, INACTIVE_DOCTOR,
                new Command(FUTURE, null, null, null, null, null, false)))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.CONFLICT);
        ClinicPrincipal noClinic = new ClinicPrincipal(UUID.randomUUID(), UUID.randomUUID(),
                ClinicRole.ADMIN, null, "Ghost", null);
        assertThatThrownBy(() -> service.list(noClinic, DOCTOR, null, null, null))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("t_doctor_unavailability")).isZero();
    }

    private void assertBadRequest(Command command) {
        assertThatThrownBy(() -> service.create(RECEPTION, DOCTOR, command))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---------- schema / seed helpers ----------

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
                    specialization VARCHAR(100), consult_mins INT NOT NULL DEFAULT 15,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_unavailability (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    unavailable_date DATE NOT NULL, from_time TIME, to_time TIME,
                    kind VARCHAR(20) NOT NULL DEFAULT 'BREAK', reason_internal VARCHAR(1000),
                    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT', created_by VARCHAR(100),
                    confirmed_by VARCHAR(100), confirmed_at TIMESTAMP WITH TIME ZONE,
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
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_patient_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    phone_e164 VARCHAR(20) NOT NULL, full_name VARCHAR(150),
                    opted_out BOOLEAN NOT NULL DEFAULT FALSE)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    patient_id UUID, slot_window_id UUID NOT NULL, queue_position INT,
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
                    appointment_date DATE NOT NULL, window_start TIME NOT NULL,
                    window_end TIME NOT NULL,
                    status VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
                    attempts INT NOT NULL DEFAULT 0,
                    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    claimed_at TIMESTAMP WITH TIME ZONE, sent_at TIMESTAMP WITH TIME ZONE,
                    last_error_code VARCHAR(50), last_error_message VARCHAR(1000),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT uq_notification_outbox_key UNIQUE (idempotency_key),
                    CONSTRAINT uq_notification_outbox_appointment_kind
                        UNIQUE (unavailability_id, appointment_id, notice_kind))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_unavailability_audit_event (
                    id UUID PRIMARY KEY, seq BIGINT GENERATED ALWAYS AS IDENTITY,
                    clinic_id UUID NOT NULL, unavailability_id UUID NOT NULL,
                    event_type VARCHAR(40) NOT NULL, actor VARCHAR(100), appointment_id UUID,
                    affected_count INT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_unavailability_audit_event_type CHECK (event_type IN (
                        'CREATED', 'PREVIEWED', 'CONFIRMED', 'NOTIFICATIONS_ENQUEUED',
                        'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED', 'REVOKED')))
                """).update();
    }

    private void clinic(UUID id, String name) {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, :name, :pn, '+919800000000')")
                .param("id", id).param("name", name).param("pn", "pn-" + id).update();
    }

    private void doctor(UUID id, UUID clinicId, String name, boolean active) {
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name, specialization, is_active) "
                        + "VALUES (:id, :c, :name, 'General', :active)")
                .param("id", id).param("c", clinicId).param("name", name)
                .param("active", active).update();
    }

    private UUID window(UUID doctorId, LocalDate date, String code, int startHour, int endHour) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count)
                        VALUES (:id, :c, :d, :date, :code, :start, :end, 4, 1)
                        """)
                .param("id", id).param("c", CLINIC).param("d", doctorId).param("date", date)
                .param("code", code).param("start", LocalTime.of(startHour, 0))
                .param("end", LocalTime.of(endHour, 0)).update();
        return id;
    }

    private UUID appointment(UUID windowId, String status, int queue, String patientName) {
        UUID doctorId = jdbc.sql("SELECT doctor_id FROM t_slot_windows WHERE id = :id")
                .param("id", windowId).query(UUID.class).single();
        UUID patientId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, full_name) "
                        + "VALUES (:id, :c, '+919800000001', :name)")
                .param("id", patientId).param("c", CLINIC).param("name", patientName).update();
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position, status)
                        VALUES (:id, :c, :d, :p, :w, :q, :s)
                        """)
                .param("id", id).param("c", CLINIC).param("d", doctorId).param("p", patientId)
                .param("w", windowId).param("q", queue).param("s", status).update();
        return id;
    }

    private FollowUp followUp(UUID unavailabilityId, UUID appointmentId, String patientName) {
        return new FollowUp(FollowUpReason.NON_RESPONDER, CLINIC, unavailabilityId,
                appointmentId, "RESCHEDULE_REQUIRED", 1, UUID.randomUUID(), patientName,
                "+919800000001", DOCTOR, "Dr A", FUTURE, LocalTime.of(9, 0),
                LocalTime.of(10, 0), NotificationOutboxRepository.Status.SENT, 1,
                Instant.now(), null, null, null, null, null, null, null);
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private String windowStatus(UUID windowId) {
        return jdbc.sql("SELECT status FROM t_slot_windows WHERE id = :id")
                .param("id", windowId).query(String.class).single();
    }

    private String appointmentStatus(UUID appointmentId) {
        return jdbc.sql("SELECT status FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(String.class).single();
    }
}
