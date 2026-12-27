package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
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

import com.shivam.doctordesk.booking.UnavailabilityService.Confirmation;
import com.shivam.doctordesk.booking.UnavailabilityService.Preview;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.notification.UnavailabilityNotificationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service tests against H2 (PostgreSQL mode) with DDL mirroring migrations
 * V2 + V5, wired through a real Spring transaction manager so the atomicity
 * of the preview (record insert + window deactivation + appointment marking)
 * is exercised, not mocked. Flyway stays disabled, matching the existing
 * test setup.
 */
class UnavailabilityServiceTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID OTHER_DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcDataSource dataSource;
    private JdbcClient jdbc;
    private BookingRepository booking;
    private DoctorUnavailabilityRepository unavailability;
    private AnnotationConfigApplicationContext context;
    private UnavailabilityService service;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:unavailability-service-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        booking = new BookingRepository(jdbc);
        unavailability = new DoctorUnavailabilityRepository(jdbc);
        createSchema();
        seedClinicAndDoctors();
        service = startService(dataSource, unavailability);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    /** Builds the service as a Spring bean so @Transactional really proxies it. */
    private UnavailabilityService startService(DataSource dataSource,
                                               DoctorUnavailabilityRepository repository) {
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(DoctorUnavailabilityRepository.class, () -> repository);
        context.registerBean(ClinicRepository.class, () -> new ClinicRepository(jdbc));
        context.registerBean(NotificationOutboxRepository.class,
                () -> new NotificationOutboxRepository(jdbc));
        context.registerBean(UnavailabilityNotificationService.class,
                () -> new UnavailabilityNotificationService(new NotificationOutboxRepository(jdbc), java.time.Clock.systemUTC()));
        context.registerBean(UnavailabilityService.class,
                () -> new UnavailabilityService(repository, new ClinicRepository(jdbc),
                        new UnavailabilityNotificationService(new NotificationOutboxRepository(jdbc), java.time.Clock.systemUTC()),
                        new UnavailabilityAuditRepository(jdbc)));
        context.refresh();
        return context.getBean(UnavailabilityService.class);
    }

    @Test
    void fullDayPreviewBlocksEveryWindowAndMarksOnlyEligibleAppointments() {
        UUID morning = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID lateMorning = window(DOCTOR, DATE, "LATE", 10, 11);
        UUID otherDoctorWindow = window(OTHER_DOCTOR, DATE, "OTHER_DOC", 9, 10);
        UUID otherDateWindow = window(DOCTOR, DATE.plusDays(1), "NEXT_DAY", 9, 10);

        UUID booked = appointment(morning, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID confirmed = appointment(lateMorning, AppointmentStatus.CONFIRMED, 1);
        UUID completed = appointment(morning, AppointmentStatus.COMPLETED, 2);
        UUID noShow = appointment(morning, AppointmentStatus.NO_SHOW, 3);
        UUID cancelled = appointment(lateMorning, AppointmentStatus.CANCELLED, 2);
        UUID overflow = appointment(lateMorning, AppointmentStatus.OVERFLOW_REVIEW, 3);
        UUID otherDoctorAppt = appointment(otherDoctorWindow, OTHER_DOCTOR,
                AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID otherDateAppt = appointment(otherDateWindow, AppointmentStatus.BOOKED_EXPECTED, 1);

        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "family function", "receptionist-1");

        assertThat(preview.isFullDay()).isTrue();
        assertThat(preview.unavailability().status()).isEqualTo(Status.DRAFT);
        assertThat(preview.unavailability().kind()).isEqualTo(Kind.LEAVE);
        assertThat(preview.affectedWindowIds()).containsExactly(morning, lateMorning);
        assertThat(preview.affectedWindowCount()).isEqualTo(2);
        assertThat(preview.newlyBlockedWindowCount()).isEqualTo(2);
        assertThat(preview.affectedAppointmentIds()).containsExactly(booked, confirmed);
        assertThat(preview.affectedAppointmentCount()).isEqualTo(2);
        assertThat(preview.newlyMarkedAppointmentCount()).isEqualTo(2);

        // Record persisted as DRAFT: nothing has been notified yet.
        assertThat(unavailability.findById(CLINIC, preview.unavailability().id()))
                .get().extracting(DoctorUnavailability::status).isEqualTo(Status.DRAFT);

        // Affected windows are deactivated in every flag booking checks.
        assertWindowState(morning, false, false, SlotWindowStatus.BLOCKED);
        assertWindowState(lateMorning, false, false, SlotWindowStatus.BLOCKED);
        assertWindowState(otherDoctorWindow, true, true, SlotWindowStatus.AVAILABLE);
        assertWindowState(otherDateWindow, true, true, SlotWindowStatus.AVAILABLE);

        // Eligible appointments moved; every other state is untouched, none cancelled.
        assertThat(statusOf(booked)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(confirmed)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(completed)).isEqualTo(AppointmentStatus.COMPLETED);
        assertThat(statusOf(noShow)).isEqualTo(AppointmentStatus.NO_SHOW);
        assertThat(statusOf(cancelled)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(statusOf(overflow)).isEqualTo(AppointmentStatus.OVERFLOW_REVIEW);
        assertThat(statusOf(otherDoctorAppt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(statusOf(otherDateAppt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);

        // New bookings cannot take an affected window after the transaction.
        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, DATE)).isEmpty();
        assertThat(booking.findWindow(CLINIC, morning)).isEmpty();
        assertThat(seatUpdate(morning, DOCTOR)).isZero();
        assertThat(seatUpdate(lateMorning, DOCTOR)).isZero();
        // ...while the same doctor next day, and the other doctor, still book.
        assertThat(seatUpdate(otherDateWindow, DOCTOR)).isEqualTo(1);
        assertThat(seatUpdate(otherDoctorWindow, OTHER_DOCTOR)).isEqualTo(1);
    }

    @Test
    void partialRangeAffectsOnlyOverlappingWindowsIncludingPartlyCoveredOnes() {
        UUID endsAtRangeStart = window(DOCTOR, DATE, "W0930", LocalTime.of(9, 30), LocalTime.of(10, 30));
        UUID partlyCovered = window(DOCTOR, DATE, "W1011", LocalTime.of(10, 0), LocalTime.of(11, 0));
        UUID fullyInside = window(DOCTOR, DATE, "W1112", LocalTime.of(11, 0), LocalTime.of(12, 0));
        UUID startsAtRangeEnd = window(DOCTOR, DATE, "W1213", LocalTime.of(12, 0), LocalTime.of(13, 0));

        UUID untouchedEarly = appointment(endsAtRangeStart, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID affectedPartly = appointment(partlyCovered, AppointmentStatus.CONFIRMED, 1);
        UUID affectedInside = appointment(fullyInside, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID untouchedLate = appointment(startsAtRangeEnd, AppointmentStatus.BOOKED_EXPECTED, 1);

        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE,
                LocalTime.of(10, 30), LocalTime.of(12, 0), Kind.BREAK, null, "receptionist-1");

        assertThat(preview.isFullDay()).isFalse();
        assertThat(preview.affectedWindowIds()).containsExactly(partlyCovered, fullyInside);
        assertThat(preview.affectedAppointmentIds()).containsExactly(affectedPartly, affectedInside);
        assertWindowState(endsAtRangeStart, true, true, SlotWindowStatus.AVAILABLE);
        assertWindowState(partlyCovered, false, false, SlotWindowStatus.BLOCKED);
        assertWindowState(fullyInside, false, false, SlotWindowStatus.BLOCKED);
        assertWindowState(startsAtRangeEnd, true, true, SlotWindowStatus.AVAILABLE);
        assertThat(statusOf(untouchedEarly)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(statusOf(affectedPartly)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(affectedInside)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(untouchedLate)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(seatUpdate(partlyCovered, DOCTOR)).isZero();
        assertThat(seatUpdate(startsAtRangeEnd, DOCTOR)).isEqualTo(1);
    }

    @Test
    void previewWithNoWindowsOrAppointmentsIsZeroAndStillPersistsDraft() {
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, null);

        assertThat(preview.affectedWindowIds()).isEmpty();
        assertThat(preview.affectedAppointmentIds()).isEmpty();
        assertThat(preview.affectedWindowCount()).isZero();
        assertThat(preview.affectedAppointmentCount()).isZero();
        assertThat(preview.newlyBlockedWindowCount()).isZero();
        assertThat(preview.newlyMarkedAppointmentCount()).isZero();
        assertThat(unavailability.findById(CLINIC, preview.unavailability().id())).isPresent();
    }

    @Test
    void applyPreviewOnExistingDraftIsRepeatableWithoutDoubleApplying() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID alreadyMarked = appointment(win, AppointmentStatus.RESCHEDULE_REQUIRED, 2);
        DoctorUnavailability draft = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, "receptionist-1");

        Preview first = service.applyPreview(CLINIC, draft.id());
        long versionAfterFirst = windowVersion(win);
        Preview second = service.applyPreview(CLINIC, draft.id());

        assertThat(first.affectedWindowIds()).containsExactly(win);
        assertThat(first.affectedAppointmentIds()).containsExactly(appt, alreadyMarked);
        assertThat(first.newlyBlockedWindowCount()).isEqualTo(1);
        assertThat(first.newlyMarkedAppointmentCount()).isEqualTo(1);
        // Double submit reports the same preview but changes nothing again.
        assertThat(second.affectedWindowIds()).isEqualTo(first.affectedWindowIds());
        assertThat(second.affectedAppointmentIds()).isEqualTo(first.affectedAppointmentIds());
        assertThat(second.newlyBlockedWindowCount()).isZero();
        assertThat(second.newlyMarkedAppointmentCount()).isZero();
        assertThat(windowVersion(win)).isEqualTo(versionAfterFirst);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void applyPreviewRejectsUnknownAndNonDraftRecordsWithoutTouchingWindows() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);
        DoctorUnavailability notified = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, null);
        unavailability.updateStatus(CLINIC, notified.id(), Status.NOTIFIED);
        DoctorUnavailability closed = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, null, null);
        unavailability.updateStatus(CLINIC, closed.id(), Status.CLOSED);

        assertThatThrownBy(() -> service.applyPreview(CLINIC, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.applyPreview(OTHER_CLINIC, notified.id()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.applyPreview(CLINIC, notified.id()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.applyPreview(CLINIC, closed.id()))
                .isInstanceOf(IllegalStateException.class);

        assertWindowState(win, true, true, SlotWindowStatus.AVAILABLE);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
    }

    @Test
    void createPreviewRejectsInvalidRangeAndForeignDoctorWithoutPersistingAnything() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);

        assertThatThrownBy(() -> service.createPreview(CLINIC, DOCTOR, DATE,
                LocalTime.of(10, 0), null, Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPreview(CLINIC, DOCTOR, DATE,
                null, LocalTime.of(12, 0), Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPreview(CLINIC, DOCTOR, DATE,
                LocalTime.of(12, 0), LocalTime.of(10, 0), Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPreview(CLINIC, UUID.randomUUID(), DATE,
                null, null, Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPreview(OTHER_CLINIC, DOCTOR, DATE,
                null, null, Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPreview(CLINIC, DOCTOR, null,
                null, null, Kind.BREAK, null, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.createPreview(CLINIC, DOCTOR, DATE,
                null, null, null, null, null))
                .isInstanceOf(NullPointerException.class);

        assertThat(unavailability.findForDoctorOnDate(CLINIC, DOCTOR, DATE)).isEmpty();
        assertWindowState(win, true, true, SlotWindowStatus.AVAILABLE);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
    }

    @Test
    void failureAfterBlockingRollsBackRecordWindowsAndAppointmentsTogether() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);

        // Repository that blows up at the marking step, after the record insert
        // and the window deactivation have already run in the transaction.
        DoctorUnavailabilityRepository failing = new DoctorUnavailabilityRepository(jdbc) {
            @Override
            public int markEligibleAppointmentsRescheduleRequired(DoctorUnavailability record) {
                throw new IllegalStateException("simulated failure while marking appointments");
            }
        };
        context.close();
        service = startService(dataSource, failing);

        assertThatThrownBy(() -> service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, "receptionist-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simulated failure");

        // Nothing persisted: no record, window still bookable, appointment untouched.
        assertThat(unavailability.findForDoctorOnDate(CLINIC, DOCTOR, DATE)).isEmpty();
        assertWindowState(win, true, true, SlotWindowStatus.AVAILABLE);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(seatUpdate(win, DOCTOR)).isEqualTo(1);
    }

    @Test
    void previewListsAreImmutableCopies() {
        DoctorUnavailability record = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, null);
        List<UUID> windows = new java.util.ArrayList<>(List.of(UUID.randomUUID()));
        List<UUID> appointments = new java.util.ArrayList<>(List.of(UUID.randomUUID()));
        Preview preview = new Preview(record, windows, appointments, 1, 1);
        windows.clear();
        appointments.clear();

        assertThat(preview.affectedWindowCount()).isEqualTo(1);
        assertThat(preview.affectedAppointmentCount()).isEqualTo(1);
        assertThatThrownBy(() -> preview.affectedWindowIds().add(UUID.randomUUID()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new Preview(null, List.of(), List.of(), 0, 0))
                .isInstanceOf(NullPointerException.class);
    }


    @Test
    void confirmRecordsStaffDecisionExactlyOnceAndRepeatIsIdempotent() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID booked = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID confirmedAppt = appointment(win, AppointmentStatus.CONFIRMED, 2);
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "family function", "receptionist-1");
        UUID id = preview.unavailability().id();
        assertThat(preview.unavailability().status()).isEqualTo(Status.DRAFT);

        Confirmation first = service.confirm(CLINIC, id);
        long versionAfterConfirm = windowVersion(win);
        Confirmation repeat = service.confirm(CLINIC, id);

        assertThat(first.alreadyConfirmed()).isFalse();
        // Confirmation enqueues the notices (issue #16) and only then marks
        // the record NOTIFIED, in the same transaction.
        assertThat(first.unavailability().status()).isEqualTo(Status.NOTIFIED);
        assertThat(first.affectedAppointmentIds()).containsExactly(booked, confirmedAppt);
        assertThat(first.affectedAppointmentCount()).isEqualTo(2);
        assertThat(first.enqueuedNotificationCount()).isEqualTo(2);
        assertThat(first.newlyEnqueuedCount()).isEqualTo(2);
        // Duplicate confirmation: same result, nothing enqueued twice.
        assertThat(repeat.alreadyConfirmed()).isTrue();
        assertThat(repeat.unavailability().status()).isEqualTo(Status.NOTIFIED);
        assertThat(repeat.affectedAppointmentIds()).isEqualTo(first.affectedAppointmentIds());
        assertThat(repeat.enqueuedNotificationCount()).isEqualTo(2);
        assertThat(repeat.newlyEnqueuedCount()).isZero();
        assertThat(windowVersion(win)).isEqualTo(versionAfterConfirm);
        assertThat(unavailability.findById(CLINIC, id))
                .get().extracting(DoctorUnavailability::status).isEqualTo(Status.NOTIFIED);
        assertThat(statusOf(booked)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void confirmAppliesImpactForDraftCreatedWithoutPreview() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);
        DoctorUnavailability draft = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, "receptionist-1");

        Confirmation confirmation = service.confirm(CLINIC, draft.id());

        assertThat(confirmation.alreadyConfirmed()).isFalse();
        assertThat(confirmation.unavailability().status()).isEqualTo(Status.NOTIFIED);
        assertThat(confirmation.enqueuedNotificationCount()).isEqualTo(1);
        assertThat(confirmation.affectedAppointmentIds()).containsExactly(appt);
        assertWindowState(win, false, false, SlotWindowStatus.BLOCKED);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void confirmAfterNotificationIsStillIdempotentAndClosedIsRejected() {
        UUID win = window(DOCTOR, DATE, "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.RESCHEDULE_REQUIRED, 1);
        DoctorUnavailability notified = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, null);
        unavailability.updateStatus(CLINIC, notified.id(), Status.NOTIFIED);
        DoctorUnavailability closed = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, null, null);
        unavailability.updateStatus(CLINIC, closed.id(), Status.CLOSED);

        Confirmation repeat = service.confirm(CLINIC, notified.id());

        assertThat(repeat.alreadyConfirmed()).isTrue();
        assertThat(repeat.unavailability().status()).isEqualTo(Status.NOTIFIED);
        assertThat(repeat.affectedAppointmentIds()).containsExactly(appt);
        assertThatThrownBy(() -> service.confirm(CLINIC, closed.id()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.confirm(CLINIC, UUID.randomUUID()))
                .isInstanceOf(UnavailabilityNotFoundException.class);
        assertThatThrownBy(() -> service.confirm(OTHER_CLINIC, notified.id()))
                .isInstanceOf(UnavailabilityNotFoundException.class);
    }

    @Test
    void previewAfterConfirmationIsRejected() {
        Preview preview = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.BREAK, null, null);
        service.confirm(CLINIC, preview.unavailability().id());

        assertThatThrownBy(() -> service.applyPreview(CLINIC, preview.unavailability().id()))
                .isInstanceOf(IllegalStateException.class);
    }

    // ---------- portal impact preview + revoke (issue #36) ----------

    @Test
    void previewImpactIsDryRunPartialOverlapAndZeroBookings() {
        UUID early = window(DOCTOR, DATE, "W0910", 9, 10);
        UUID mid = window(DOCTOR, DATE, "W1011", 10, 11);
        UUID late = window(DOCTOR, DATE, "W1112", 11, 12);
        UUID earlyAppt = appointment(early, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID midAppt = appointment(mid, AppointmentStatus.CONFIRMED, 1);
        appointment(late, AppointmentStatus.CANCELLED, 1);

        var impact = service.previewImpact(CLINIC, DOCTOR, DATE,
                LocalTime.of(10, 30), LocalTime.of(12, 0));

        assertThat(impact.affectedWindowCount()).isEqualTo(2);
        assertThat(impact.windows()).extracting(w -> w.id()).containsExactly(mid, late);
        // Cancelled appointments are not impact; the booked one is listed.
        assertThat(impact.affectedAppointmentCount()).isEqualTo(1);
        assertThat(impact.appointments()).extracting(a -> a.appointmentId())
                .containsExactly(midAppt);
        // Dry run: nothing persisted, blocked or marked.
        assertThat(unavailability.listForDoctor(CLINIC, DOCTOR, null, null, null)).isEmpty();
        assertWindowState(mid, true, true, SlotWindowStatus.AVAILABLE);
        assertThat(statusOf(midAppt)).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(statusOf(earlyAppt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);

        var zero = service.previewImpact(CLINIC, DOCTOR, DATE.plusDays(3), null, null);
        assertThat(zero.affectedWindowCount()).isZero();
        assertThat(zero.affectedAppointmentCount()).isZero();
        assertThatThrownBy(() -> service.previewImpact(CLINIC, UUID.randomUUID(), DATE, null, null))
                .isInstanceOf(DoctorNotInClinicException.class);
        assertThatThrownBy(() -> service.previewImpact(CLINIC, DOCTOR, DATE,
                LocalTime.of(11, 0), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void revokeDraftRestoresFutureWindowsOnlyAndKeepsOtherOpenCover() {
        UUID pastWindow = window(DOCTOR, DATE, "W0910", 9, 10);
        UUID futureWindow = window(DOCTOR, DATE, "W1011", 10, 11);
        UUID coveredWindow = window(DOCTOR, DATE, "W1112", 11, 12);
        UUID pastAppt = appointment(pastWindow, AppointmentStatus.BOOKED_EXPECTED, 1);
        UUID futureAppt = appointment(futureWindow, AppointmentStatus.CONFIRMED, 1);
        UUID coveredAppt = appointment(coveredWindow, AppointmentStatus.BOOKED_EXPECTED, 1);
        Preview draft = service.createPreview(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "sick", "reception");
        // A second open record still covers 11:00-12:00 after the revoke.
        service.createPreview(CLINIC, DOCTOR, DATE, LocalTime.of(11, 0), LocalTime.of(12, 0),
                Kind.BREAK, null, "reception");

        var revocation = service.revoke(CLINIC, draft.unavailability().id(), "Ritu",
                DATE, LocalTime.of(10, 30));

        assertThat(revocation.alreadyRevoked()).isFalse();
        assertThat(revocation.patientsNotified()).isFalse();
        assertThat(revocation.unavailability().status()).isEqualTo(Status.CLOSED);
        assertThat(revocation.restoredWindowCount()).isEqualTo(1);
        assertThat(revocation.restoredAppointmentCount()).isEqualTo(1);
        // Past window/appointment and other-covered window/appointment stand.
        assertWindowState(pastWindow, false, false, SlotWindowStatus.BLOCKED);
        assertWindowState(futureWindow, true, true, SlotWindowStatus.AVAILABLE);
        assertWindowState(coveredWindow, false, false, SlotWindowStatus.BLOCKED);
        assertThat(statusOf(pastAppt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(futureAppt)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(statusOf(coveredAppt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        // Audited with actor + restored count; repeat revoke is a no-op.
        assertThat(jdbc.sql("SELECT actor || ':' || affected_count FROM t_unavailability_audit_event "
                        + "WHERE event_type = 'REVOKED'").query(String.class).single())
                .isEqualTo("Ritu:1");
        var repeat = service.revoke(CLINIC, draft.unavailability().id(), "Ritu",
                DATE, LocalTime.of(10, 30));
        assertThat(repeat.alreadyRevoked()).isTrue();
        assertThat(repeat.restoredWindowCount()).isZero();
    }

    @Test
    void revokeNotifiedRestoresWindowsButKeepsPatientDecisionPending() {
        UUID win = window(DOCTOR, DATE.plusDays(1), "MORNING", 9, 10);
        UUID appt = appointment(win, AppointmentStatus.BOOKED_EXPECTED, 1);
        Preview draft = service.createPreview(CLINIC, DOCTOR, DATE.plusDays(1), null, null,
                Kind.LEAVE, null, "reception");
        service.confirm(CLINIC, draft.unavailability().id(), "reception");

        var revocation = service.revoke(CLINIC, draft.unavailability().id(), "reception",
                DATE, LocalTime.of(10, 0));

        assertThat(revocation.patientsNotified()).isTrue();
        assertThat(revocation.restoredWindowCount()).isEqualTo(1);
        assertThat(revocation.restoredAppointmentCount()).isZero();
        assertWindowState(win, true, true, SlotWindowStatus.AVAILABLE);
        assertThat(statusOf(appt)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
    }

    @Test
    void revokeRejectsPastEndedAndUnknownRecords() {
        DoctorUnavailability past = unavailability.insert(CLINIC, DOCTOR, DATE.minusDays(1),
                null, null, Kind.LEAVE, null, null);
        DoctorUnavailability ended = unavailability.insert(CLINIC, DOCTOR, DATE,
                LocalTime.of(8, 0), LocalTime.of(9, 0), Kind.BREAK, null, null);

        assertThatThrownBy(() -> service.revoke(CLINIC, past.id(), "r", DATE, LocalTime.of(10, 0)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.revoke(CLINIC, ended.id(), "r", DATE, LocalTime.of(10, 0)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.revoke(CLINIC, UUID.randomUUID(), "r",
                DATE, LocalTime.of(10, 0)))
                .isInstanceOf(UnavailabilityNotFoundException.class);
        assertThatThrownBy(() -> service.revoke(OTHER_CLINIC, past.id(), "r",
                DATE, LocalTime.of(10, 0)))
                .isInstanceOf(UnavailabilityNotFoundException.class);
    }

    @Test
    void listForDoctorFiltersByRangeAndStatus() {
        service.createPreview(CLINIC, DOCTOR, DATE, null, null, Kind.LEAVE, null, null);
        Preview later = service.createPreview(CLINIC, DOCTOR, DATE.plusDays(2),
                LocalTime.of(11, 0), LocalTime.of(12, 0), Kind.BREAK, null, null);
        service.revoke(CLINIC, later.unavailability().id(), "r", DATE, LocalTime.of(9, 0));

        assertThat(unavailability.listForDoctor(CLINIC, DOCTOR, null, null, null)).hasSize(2);
        assertThat(unavailability.listForDoctor(CLINIC, DOCTOR, DATE.plusDays(1), null, null))
                .hasSize(1);
        assertThat(unavailability.listForDoctor(CLINIC, DOCTOR, null, DATE, null)).hasSize(1);
        assertThat(unavailability.listForDoctor(CLINIC, DOCTOR, null, null, Status.CLOSED))
                .extracting(DoctorUnavailability::id)
                .containsExactly(later.unavailability().id());
        assertThat(unavailability.listForDoctor(OTHER_CLINIC, DOCTOR, null, null, null))
                .isEmpty();
    }

    // ---------- schema / seed helpers (DDL mirrors migrations V2 + V5) ----------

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
                    confirmed_by VARCHAR(100), confirmed_at TIMESTAMP WITH TIME ZONE,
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
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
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
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_appointment_status
                        CHECK (status IN ('BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
                                          'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW')))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_patient_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    phone_e164 VARCHAR(20) NOT NULL, full_name VARCHAR(150),
                    opted_out BOOLEAN NOT NULL DEFAULT FALSE)
                """).update();
        // Mirrors migrations V7 (issue #16) + V8 (issue #18).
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
                        'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED', 'REVOKED')))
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

    private UUID window(UUID doctorId, LocalDate date, String code, int startHour, int endHour) {
        return window(doctorId, date, code, LocalTime.of(startHour, 0), LocalTime.of(endHour, 0));
    }

    private UUID window(UUID doctorId, LocalDate date, String code, LocalTime start, LocalTime end) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count)
                        VALUES (:id, :c, :d, :date, :code, :start, :end, 4, 1)
                        """)
                .param("id", id).param("c", CLINIC).param("d", doctorId).param("date", date)
                .param("code", code).param("start", start).param("end", end)
                .update();
        return id;
    }

    private UUID appointment(UUID windowId, AppointmentStatus status, int queuePosition) {
        return appointment(windowId, DOCTOR, status, queuePosition);
    }

    private UUID appointment(UUID windowId, UUID doctorId, AppointmentStatus status, int queuePosition) {
        UUID id = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164) VALUES (:id, :c, :phone)")
                .param("id", patientId).param("c", CLINIC).param("phone", "+919800000001").update();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position, status)
                        VALUES (:id, :c, :d, :p, :w, :q, :s)
                        """)
                .param("id", id).param("c", CLINIC).param("d", doctorId)
                .param("p", patientId).param("w", windowId)
                .param("q", queuePosition).param("s", status.name())
                .update();
        return id;
    }


    /**
     * The seat-taking guard of BookingRepository.takeSeat, minus its Postgres
     * RETURNING clause (unsupported by H2): returns 1 when a seat could be
     * taken, 0 when the window is blocked, full or not the doctor's.
     */
    private int seatUpdate(UUID windowId, UUID doctorId) {
        return jdbc.sql("""
                        UPDATE t_slot_windows
                        SET booked_count = booked_count + 1, version = version + 1, updated_at = NOW()
                        WHERE id = :w AND clinic_id = :c AND doctor_id = :d
                          AND is_active = TRUE AND is_available = TRUE AND status = 'AVAILABLE'
                          AND booked_count < capacity
                        """)
                .param("w", windowId).param("c", CLINIC).param("d", doctorId)
                .update();
    }

    private AppointmentStatus statusOf(UUID appointmentId) {
        return AppointmentStatus.fromDb(jdbc.sql("SELECT status FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(String.class).single());
    }

    private long windowVersion(UUID windowId) {
        return jdbc.sql("SELECT version FROM t_slot_windows WHERE id = :id")
                .param("id", windowId).query(Long.class).single();
    }

    private void assertWindowState(UUID windowId, boolean active, boolean available,
                                   SlotWindowStatus status) {
        jdbc.sql("SELECT is_active, is_available, status FROM t_slot_windows WHERE id = :id")
                .param("id", windowId)
                .query((rs, i) -> {
                    assertThat(rs.getBoolean("is_active")).isEqualTo(active);
                    assertThat(rs.getBoolean("is_available")).isEqualTo(available);
                    assertThat(SlotWindowStatus.fromDb(rs.getString("status"))).isEqualTo(status);
                    return windowId;
                })
                .single();
    }
}
