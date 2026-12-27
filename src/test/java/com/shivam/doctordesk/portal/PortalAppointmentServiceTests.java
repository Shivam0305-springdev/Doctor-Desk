package com.shivam.doctordesk.portal;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalAppointmentRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.portal.PortalAppointmentService.AppointmentDetail;
import com.shivam.doctordesk.portal.PortalAppointmentService.DayView;
import com.shivam.doctordesk.portal.PortalAppointmentService.PageView;
import com.shivam.doctordesk.portal.PortalAppointmentService.RescheduleResponse;
import com.shivam.doctordesk.portal.PortalAppointmentService.WalkInCommand;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Portal appointment management against H2 (PostgreSQL mode), issue #34,
 * wired through a real Spring transaction manager so the walk-in,
 * transition and reschedule transactions really commit/roll back:
 * tenant isolation, doctor-own-only role rules, the status state
 * machine, exactly-once seat return on double-cancel, walk-in
 * create-or-match into the same atomic seat path as WhatsApp (including
 * a full window), atomic portal reschedule with WhatsApp notice, day
 * view aggregation and the staff audit trail. DDL mirrors the columns
 * and constraints of migrations V2/V5/V10/V14/V15 these paths touch.
 */
class PortalAppointmentServiceTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID OTHER_DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.now().plusDays(7);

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
    private OutboundMessenger outbound;
    private AnnotationConfigApplicationContext context;
    private PortalAppointmentService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:portal-appointments-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        clinic(CLINIC, "City Clinic");
        clinic(OTHER_CLINIC, "Other Clinic");
        doctor(DOCTOR, CLINIC, "Dr A", "General");
        doctor(OTHER_DOCTOR, CLINIC, "Dr B", "Dental");

        outbound = mock(OutboundMessenger.class);
        when(outbound.send(any(), anyString(), anyString(), any()))
                .thenReturn(SendOutcome.sent());

        PortalAppointmentRepository portal = new PortalAppointmentRepository(jdbc);
        BookingRepository booking = new BookingRepository(jdbc);
        ClinicRepository clinics = new ClinicRepository(jdbc);
        BookingService bookingService = new BookingService(booking,
                new UnavailabilityAuditRepository(jdbc));
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(PortalAppointmentService.class, () -> new PortalAppointmentService(
                portal, booking, bookingService, clinics, outbound,
                context.getBean(PlatformTransactionManager.class)));
        context.refresh();
        service = context.getBean(PortalAppointmentService.class);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    // ---------- list / get / tenant isolation / roles ----------

    @Test
    void listFiltersByDateDoctorStatusAndSearchWithPagination() {
        UUID morning = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 2, true);
        UUID evening = window(CLINIC, OTHER_DOCTOR, DATE, LocalTime.of(17, 0), 4, 1, true);
        UUID rahul = patient(CLINIC, "+919876543210", "Rahul Sharma", "PATIENT_CONFIRMED", false);
        UUID priya = patient(CLINIC, "+919123456780", "Priya Nair", "WHATSAPP_PROFILE", false);
        UUID amit = patient(CLINIC, "+919555555555", "Amit Verma", null, false);
        appointment(CLINIC, DOCTOR, rahul, morning, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);
        appointment(CLINIC, DOCTOR, priya, morning, 2,
                AppointmentStatus.CONFIRMED, AppointmentSource.WALK_IN);
        appointment(CLINIC, OTHER_DOCTOR, amit, evening, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.PORTAL);

        PageView all = service.list(RECEPTION, DATE, null, null, null, 0, 20);
        assertThat(all.totalElements()).isEqualTo(3);
        assertThat(all.content()).extracting(s -> s.patient().name())
                .containsExactly("Rahul Sharma", "Priya Nair", "Amit Verma");

        assertThat(service.list(RECEPTION, DATE, DOCTOR, null, null, 0, 20).totalElements())
                .isEqualTo(2);
        assertThat(service.list(RECEPTION, DATE, null, AppointmentStatus.CONFIRMED, null, 0, 20)
                .content()).extracting(s -> s.patient().name()).containsExactly("Priya Nair");
        // Search by name substring (case-insensitive) and by phone digits.
        assertThat(service.list(RECEPTION, DATE, null, null, "rahul", 0, 20).content())
                .extracting(s -> s.patient().phone()).containsExactly("+919876543210");
        assertThat(service.list(RECEPTION, DATE, null, null, "123456780", 0, 20).content())
                .extracting(s -> s.patient().name()).containsExactly("Priya Nair");
        // A LIKE wildcard in the search term matches literally, not everyone.
        assertThat(service.list(RECEPTION, DATE, null, null, "%", 0, 20).totalElements())
                .isZero();
        // Other dates are empty; pagination metadata is exact.
        assertThat(service.list(RECEPTION, DATE.plusDays(1), null, null, null, 0, 20)
                .totalElements()).isZero();
        PageView page = service.list(RECEPTION, DATE, null, null, null, 1, 2);
        assertThat(page.content()).hasSize(1);
        assertThat(page.totalElements()).isEqualTo(3);
        assertThat(page.totalPages()).isEqualTo(2);

        assertThatThrownBy(() -> service.list(RECEPTION, DATE, null, null, null, -1, 20))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.list(RECEPTION, DATE, null, null, null, 0, 101))
                .isInstanceOf(PortalException.class);
    }

    @Test
    void tenantIsolationOtherClinicSeesNothingAndGets404() {
        UUID otherDoctor = UUID.randomUUID();
        doctor(otherDoctor, OTHER_CLINIC, "Dr Other", "General");
        UUID window = window(OTHER_CLINIC, otherDoctor, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID patient = patient(OTHER_CLINIC, "+919876543210", "Other Patient", null, false);
        UUID foreign = appointment(OTHER_CLINIC, otherDoctor, patient, window, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        assertThat(service.list(RECEPTION, DATE, null, null, null, 0, 20).totalElements())
                .isZero();
        assertThat(service.dayView(RECEPTION, DATE, null).doctors()).isEmpty();
        assertThatThrownBy(() -> service.get(RECEPTION, foreign))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.changeStatus(RECEPTION, foreign,
                AppointmentStatus.CANCELLED)).isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.NOT_FOUND));
        // The foreign appointment is untouched, seat included.
        assertThat(statusOf(foreign)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(bookedCount(window)).isEqualTo(1);
        // Its own clinic can see it.
        assertThat(service.get(OTHER_CLINIC_RECEPTION, foreign).patient().name())
                .isEqualTo("Other Patient");
    }

    @Test
    void doctorSeesAndManagesOnlyOwnAppointments() {
        UUID mine = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID theirs = window(CLINIC, OTHER_DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID p1 = patient(CLINIC, "+919876543210", "Mine", null, false);
        UUID p2 = patient(CLINIC, "+919123456780", "Theirs", null, false);
        UUID myAppt = appointment(CLINIC, DOCTOR, p1, mine, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);
        UUID theirAppt = appointment(CLINIC, OTHER_DOCTOR, p2, theirs, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        // List/day-view are silently scoped to the doctor's own day.
        assertThat(service.list(DOCTOR_USER, DATE, null, null, null, 0, 20).content())
                .extracting(s -> s.id()).containsExactly(myAppt);
        assertThat(service.dayView(DOCTOR_USER, DATE, null).doctors())
                .extracting(d -> d.doctor().id()).containsExactly(DOCTOR);
        // Explicitly asking for the colleague, or touching their
        // appointment, is a role denial (403), for every action.
        assertThatThrownBy(() -> service.list(DOCTOR_USER, DATE, OTHER_DOCTOR, null, null, 0, 20))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).status())
                        .isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> service.get(DOCTOR_USER, theirAppt))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.changeStatus(DOCTOR_USER, theirAppt,
                AppointmentStatus.CONFIRMED)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.createWalkIn(DOCTOR_USER, new WalkInCommand(
                "Walk In", "9876501234", OTHER_DOCTOR, theirs, null, null)))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.reschedule(DOCTOR_USER, myAppt, theirs, null))
                .isInstanceOf(AuthException.class);
        // Own appointment works; admin/reception manage everyone.
        assertThat(service.get(DOCTOR_USER, myAppt).doctor().name()).isEqualTo("Dr A");
        assertThat(service.get(ADMIN, theirAppt).doctor().name()).isEqualTo("Dr B");
        assertThat(service.changeStatus(RECEPTION, theirAppt, AppointmentStatus.CONFIRMED)
                .status()).isEqualTo(AppointmentStatus.CONFIRMED);
    }

    @Test
    void getReturnsPatientDoctorWindowQueueAndSource() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 3, true);
        UUID patient = patient(CLINIC, "+919876543210", "Rahul Sharma",
                "PATIENT_CONFIRMED", false);
        UUID id = appointment(CLINIC, DOCTOR, patient, window, 3,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WALK_IN);

        AppointmentDetail detail = service.get(RECEPTION, id);
        assertThat(detail.source()).isEqualTo(AppointmentSource.WALK_IN);
        assertThat(detail.queuePosition()).isEqualTo(3);
        assertThat(detail.patient().phone()).isEqualTo("+919876543210");
        assertThat(detail.doctor().specialization()).isEqualTo("General");
        assertThat(detail.window().date()).isEqualTo(DATE);
        assertThat(detail.window().capacity()).isEqualTo(4);
        assertThat(detail.window().bookedCount()).isEqualTo(3);
        assertThat(detail.window().seatsLeft()).isEqualTo(1);
        assertThat(detail.auditTrail()).isEmpty();
    }

    // ---------- status transitions ----------

    @Test
    void validTransitionChainIsAudited() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID patient = patient(CLINIC, "+919876543210", "Rahul", null, false);
        UUID id = appointment(CLINIC, DOCTOR, patient, window, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        assertThat(service.changeStatus(RECEPTION, id, AppointmentStatus.CONFIRMED).status())
                .isEqualTo(AppointmentStatus.CONFIRMED);
        AppointmentDetail done = service.changeStatus(DOCTOR_USER, id,
                AppointmentStatus.COMPLETED);
        assertThat(done.status()).isEqualTo(AppointmentStatus.COMPLETED);
        // Completed keeps the seat consumed.
        assertThat(bookedCount(window)).isEqualTo(1);
        assertThat(done.auditTrail()).hasSize(2);
        assertThat(done.auditTrail().get(0).eventType()).isEqualTo("STATUS_CHANGED");
        assertThat(done.auditTrail().get(0).actorName()).isEqualTo("Ritu Reception");
        assertThat(done.auditTrail().get(0).actorRole()).isEqualTo("RECEPTION");
        assertThat(done.auditTrail().get(0).fromStatus())
                .isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(done.auditTrail().get(0).toStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(done.auditTrail().get(1).actorRole()).isEqualTo("DOCTOR");
        assertThat(done.auditTrail().get(1).createdAt()).isNotNull();
    }

    @Test
    void invalidTransitionsAre409AndChangeNothing() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 3, true);
        UUID p1 = patient(CLINIC, "+919876543210", "Done", null, false);
        UUID p2 = patient(CLINIC, "+919123456780", "Waiting", null, false);
        UUID p3 = patient(CLINIC, "+919555555555", "Arrived", null, false);
        UUID completed = appointment(CLINIC, DOCTOR, p1, window, 1,
                AppointmentStatus.COMPLETED, AppointmentSource.WHATSAPP);
        UUID rescheduleRequired = appointment(CLINIC, DOCTOR, p2, window, 2,
                AppointmentStatus.RESCHEDULE_REQUIRED, AppointmentSource.WHATSAPP);
        UUID confirmed = appointment(CLINIC, DOCTOR, p3, window, 3,
                AppointmentStatus.CONFIRMED, AppointmentSource.WHATSAPP);

        // Terminal -> anything, reschedule-required -> confirm/complete,
        // same-status, and non-staff targets are all rejected.
        for (AppointmentStatus target : AppointmentStatus.values()) {
            if (target.isStaffTarget()) {
                assertThatThrownBy(() -> service.changeStatus(RECEPTION, completed, target))
                        .isInstanceOf(PortalException.class)
                        .satisfies(ex -> assertThat(((PortalException) ex).status())
                                .isEqualTo(HttpStatus.CONFLICT));
            }
        }
        assertThatThrownBy(() -> service.changeStatus(RECEPTION, rescheduleRequired,
                AppointmentStatus.CONFIRMED)).isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.changeStatus(RECEPTION, rescheduleRequired,
                AppointmentStatus.COMPLETED)).isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.changeStatus(RECEPTION, confirmed,
                AppointmentStatus.CONFIRMED)).isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.changeStatus(RECEPTION, confirmed,
                AppointmentStatus.BOOKED_EXPECTED))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.changeStatus(RECEPTION, confirmed, null))
                .isInstanceOf(PortalException.class);

        assertThat(statusOf(completed)).isEqualTo(AppointmentStatus.COMPLETED);
        assertThat(statusOf(rescheduleRequired))
                .isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(statusOf(confirmed)).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(bookedCount(window)).isEqualTo(3);
        assertThat(auditCount()).isZero();
    }

    @Test
    void cancelReturnsSeatExactlyOnceDoubleCancelIs409() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 2, 2, true);
        UUID p1 = patient(CLINIC, "+919876543210", "Cancel Me", null, false);
        UUID p2 = patient(CLINIC, "+919123456780", "Keep Me", null, false);
        UUID id = appointment(CLINIC, DOCTOR, p1, window, 1,
                AppointmentStatus.CONFIRMED, AppointmentSource.WHATSAPP);
        appointment(CLINIC, DOCTOR, p2, window, 2,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        assertThat(service.changeStatus(RECEPTION, id, AppointmentStatus.CANCELLED).status())
                .isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(window)).isEqualTo(1); // seat returned

        assertThatThrownBy(() -> service.changeStatus(RECEPTION, id,
                AppointmentStatus.CANCELLED))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.CONFLICT));
        assertThat(bookedCount(window)).isEqualTo(1); // not returned twice
        assertThat(auditCount()).isEqualTo(1); // only the real cancel audited

        // The freed seat can be taken by a walk-in.
        AppointmentDetail walkIn = service.createWalkIn(RECEPTION, new WalkInCommand(
                "New Walkin", "9876501234", DOCTOR, window, null, null));
        assertThat(walkIn.queuePosition()).isEqualTo(2);
        assertThat(bookedCount(window)).isEqualTo(2);
    }

    @Test
    void noShowAndRescheduleRequiredCancelAndOverflowReview() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 3, true);
        UUID p1 = patient(CLINIC, "+919876543210", "Ghost", null, false);
        UUID p2 = patient(CLINIC, "+919123456780", "Affected", null, false);
        UUID p3 = patient(CLINIC, "+919555555555", "Overflow", null, false);
        UUID noShow = appointment(CLINIC, DOCTOR, p1, window, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);
        UUID affected = appointment(CLINIC, DOCTOR, p2, window, 2,
                AppointmentStatus.RESCHEDULE_REQUIRED, AppointmentSource.WHATSAPP);
        UUID overflow = appointment(CLINIC, DOCTOR, p3, window, 3,
                AppointmentStatus.OVERFLOW_REVIEW, AppointmentSource.WHATSAPP);

        service.changeStatus(RECEPTION, noShow, AppointmentStatus.NO_SHOW);
        assertThat(bookedCount(window)).isEqualTo(3); // no-show seat stays consumed

        service.changeStatus(RECEPTION, affected, AppointmentStatus.CANCELLED);
        assertThat(bookedCount(window)).isEqualTo(2); // held seat returned

        // Overflow review: staff may accept it, then it behaves normally.
        service.changeStatus(RECEPTION, overflow, AppointmentStatus.CONFIRMED);
        service.changeStatus(RECEPTION, overflow, AppointmentStatus.COMPLETED);
        assertThat(statusOf(overflow)).isEqualTo(AppointmentStatus.COMPLETED);
    }

    // ---------- walk-in ----------

    @Test
    void walkInCreatesPatientTakesSeatAtomicallyAndAudits() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID existing = patient(CLINIC, "+919111111111", "Existing", null, false);
        appointment(CLINIC, DOCTOR, existing, window, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        AppointmentDetail detail = service.createWalkIn(RECEPTION, new WalkInCommand(
                "Walk In Patient", "9876543210", DOCTOR, window, null, "BP check"));

        assertThat(detail.source()).isEqualTo(AppointmentSource.WALK_IN);
        assertThat(detail.status()).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(detail.queuePosition()).isEqualTo(2);
        assertThat(detail.patient().phone()).isEqualTo("+919876543210");
        assertThat(detail.notes()).isEqualTo("BP check");
        assertThat(bookedCount(window)).isEqualTo(2);
        assertThat(patientNameSource("+919876543210")).isEqualTo("STAFF_ENTERED");
        assertThat(detail.auditTrail()).hasSize(1);
        assertThat(detail.auditTrail().get(0).eventType()).isEqualTo("CREATED");
        assertThat(detail.auditTrail().get(0).detail()).isEqualTo("source=WALK_IN");
        assertThat(detail.auditTrail().get(0).actorUserId()).isEqualTo(RECEPTION.userId());
    }

    @Test
    void walkInMatchesExistingPatientByPhoneAndKeepsConfirmedName() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 0, true);
        UUID existing = patient(CLINIC, "+919876543210", "Rahul Sharma",
                "PATIENT_CONFIRMED", false);

        // Same number typed at the desk in trunk-0 form, name mistyped.
        AppointmentDetail detail = service.createWalkIn(RECEPTION, new WalkInCommand(
                "Rahul Shrama", "09876543210", DOCTOR, window,
                AppointmentSource.PORTAL, null));

        assertThat(detail.patient().id()).isEqualTo(existing);
        assertThat(detail.patient().name()).isEqualTo("Rahul Sharma"); // not overwritten
        assertThat(detail.source()).isEqualTo(AppointmentSource.PORTAL);
        assertThat(patientCount()).isEqualTo(1);
    }

    @Test
    void walkInIntoFullWindowIs409AndLeavesNoTrace() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 1, 1, true);
        UUID existing = patient(CLINIC, "+919111111111", "Existing", null, false);
        appointment(CLINIC, DOCTOR, existing, window, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "Too Late", "9876543210", DOCTOR, window, null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.CONFLICT));
        assertThat(bookedCount(window)).isEqualTo(1); // never overbooked
        assertThat(appointmentCount()).isEqualTo(1);
        assertThat(patientCount()).isEqualTo(1); // patient creation rolled back
        assertThat(auditCount()).isZero();
    }

    @Test
    void walkInValidationErrors() {
        UUID window = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 0, true);
        UUID blocked = window(CLINIC, DOCTOR, DATE, LocalTime.of(11, 0), 4, 0, false);
        UUID otherWindow = window(CLINIC, OTHER_DOCTOR, DATE, LocalTime.of(10, 0), 4, 0, true);

        // Blocked window -> 409; doctor/window mismatch -> 400;
        // unknown doctor/window -> 404; forged WhatsApp source -> 400;
        // bad phone -> 400; blank name -> 400.
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", DOCTOR, blocked, null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", DOCTOR, otherWindow, null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", UUID.randomUUID(), window, null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", DOCTOR, UUID.randomUUID(), null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", DOCTOR, window, AppointmentSource.WHATSAPP, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "123", DOCTOR, window, null, null)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                " ", "9876543210", DOCTOR, window, null, null)))
                .isInstanceOf(PortalException.class);
        // Past windows cannot be booked from the portal.
        UUID pastWindow = window(CLINIC, DOCTOR, DATE.minusDays(30), LocalTime.of(10, 0),
                4, 0, true);
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", DOCTOR, pastWindow, null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(appointmentCount()).isZero();
        assertThat(patientCount()).isZero();

        // Same patient, same doctor, same day twice -> 409 duplicate.
        service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "9876543210", DOCTOR, window, null, null));
        UUID secondWindow = window(CLINIC, DOCTOR, DATE, LocalTime.of(12, 0), 4, 0, true);
        assertThatThrownBy(() -> service.createWalkIn(RECEPTION, new WalkInCommand(
                "A Patient", "+919876543210", DOCTOR, secondWindow, null, null)))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.CONFLICT));
        assertThat(bookedCount(secondWindow)).isZero();
    }

    // ---------- reschedule ----------

    @Test
    void rescheduleMovesAtomicallyPreservesSourceAuditsAndNotifies() {
        UUID morning = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 2, true);
        UUID evening = window(CLINIC, DOCTOR, DATE, LocalTime.of(17, 0), 4, 1, true);
        UUID patient = patient(CLINIC, "+919876543210", "Rahul Sharma",
                "PATIENT_CONFIRMED", false);
        UUID other = patient(CLINIC, "+919111111111", "Other", null, false);
        UUID original = appointment(CLINIC, DOCTOR, patient, morning, 2,
                AppointmentStatus.CONFIRMED, AppointmentSource.WALK_IN);
        appointment(CLINIC, DOCTOR, other, evening, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        RescheduleResponse response = service.reschedule(RECEPTION, original, evening, DOCTOR);

        assertThat(response.previousAppointmentId()).isEqualTo(original);
        assertThat(response.whatsappNotification()).isEqualTo("SENT");
        AppointmentDetail moved = response.appointment();
        assertThat(moved.id()).isNotEqualTo(original);
        assertThat(moved.status()).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(moved.source()).isEqualTo(AppointmentSource.WALK_IN); // origin kept
        assertThat(moved.queuePosition()).isEqualTo(2);
        assertThat(moved.window().id()).isEqualTo(evening);
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(morning)).isEqualTo(1); // old seat returned
        assertThat(bookedCount(evening)).isEqualTo(2); // new seat taken
        // Audit on both rows, actor recorded.
        assertThat(moved.auditTrail()).hasSize(1);
        assertThat(moved.auditTrail().get(0).eventType()).isEqualTo("RESCHEDULED");
        assertThat(moved.auditTrail().get(0).detail()).contains(original.toString());
        assertThat(service.get(RECEPTION, original).auditTrail().get(0).detail())
                .contains(moved.id().toString());
        // WhatsApp notice to the patient, idempotent per replacement.
        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<OutMsg> msg = ArgumentCaptor.forClass(OutMsg.class);
        verify(outbound).send(any(), to.capture(), key.capture(), msg.capture());
        assertThat(to.getValue()).isEqualTo("+919876543210");
        assertThat(key.getValue()).isEqualTo("portal-reschedule:" + moved.id());
        assertThat(msg.getValue().content().toString()).contains("rescheduled");
    }

    @Test
    void rescheduleFailuresLeaveOriginalAndSeatsUnchanged() {
        UUID morning = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID full = window(CLINIC, DOCTOR, DATE.plusDays(1), LocalTime.of(10, 0), 1, 1, true);
        UUID blocked = window(CLINIC, DOCTOR, DATE.plusDays(1), LocalTime.of(11, 0), 4, 0, false);
        UUID patient = patient(CLINIC, "+919876543210", "Rahul", null, false);
        UUID other = patient(CLINIC, "+919111111111", "Other", null, false);
        UUID original = appointment(CLINIC, DOCTOR, patient, morning, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);
        appointment(CLINIC, DOCTOR, other, full, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);

        assertThatThrownBy(() -> service.reschedule(RECEPTION, original, full, null))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> service.reschedule(RECEPTION, original, blocked, null))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.reschedule(RECEPTION, original, morning, null))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.reschedule(RECEPTION, original, UUID.randomUUID(), null))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.reschedule(RECEPTION, UUID.randomUUID(), full, null))
                .isInstanceOf(PortalException.class);

        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.BOOKED_EXPECTED);
        assertThat(bookedCount(morning)).isEqualTo(1);
        assertThat(bookedCount(full)).isEqualTo(1);
        assertThat(appointmentCount()).isEqualTo(2);
        assertThat(auditCount()).isZero();
        verify(outbound, never()).send(any(), anyString(), anyString(), any());

        // Terminal appointments cannot be moved either.
        service.changeStatus(RECEPTION, original, AppointmentStatus.CANCELLED);
        UUID free = window(CLINIC, DOCTOR, DATE.plusDays(2), LocalTime.of(10, 0), 4, 0, true);
        assertThatThrownBy(() -> service.reschedule(RECEPTION, original, free, null))
                .isInstanceOf(PortalException.class)
                .satisfies(ex -> assertThat(((PortalException) ex).status())
                        .isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void rescheduleRescheduleRequiredAndOptedOutPatientSkipsWhatsApp() {
        UUID morning = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, false);
        UUID nextDay = window(CLINIC, DOCTOR, DATE.plusDays(1), LocalTime.of(10, 0), 4, 0, true);
        UUID patient = patient(CLINIC, "+919876543210", "Opted Out", null, true);
        UUID original = appointment(CLINIC, DOCTOR, patient, morning, 1,
                AppointmentStatus.RESCHEDULE_REQUIRED, AppointmentSource.WHATSAPP);

        RescheduleResponse response = service.reschedule(ADMIN, original, nextDay, null);

        assertThat(response.whatsappNotification()).isEqualTo("SKIPPED_OPTED_OUT");
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(morning)).isZero();
        assertThat(bookedCount(nextDay)).isEqualTo(1);
        verify(outbound, never()).send(any(), anyString(), anyString(), any());
    }

    @Test
    void rescheduleWhatsAppFailureDoesNotUndoTheMove() {
        UUID morning = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 1, true);
        UUID evening = window(CLINIC, DOCTOR, DATE, LocalTime.of(17, 0), 4, 0, true);
        UUID patient = patient(CLINIC, "+919876543210", "Rahul", null, false);
        UUID original = appointment(CLINIC, DOCTOR, patient, morning, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);
        when(outbound.send(any(), anyString(), anyString(), any()))
                .thenReturn(SendOutcome.failed("131047", "outside window"));

        RescheduleResponse response = service.reschedule(RECEPTION, original, evening, null);

        assertThat(response.whatsappNotification()).isEqualTo("FAILED");
        assertThat(statusOf(original)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(evening)).isEqualTo(1);
    }

    // ---------- day view ----------

    @Test
    void dayViewAggregatesBookedVsCapacityWithLiveQueueOrder() {
        UUID morning = window(CLINIC, DOCTOR, DATE, LocalTime.of(10, 0), 4, 3, true);
        UUID blocked = window(CLINIC, DOCTOR, DATE, LocalTime.of(11, 0), 4, 0, false);
        UUID dental = window(CLINIC, OTHER_DOCTOR, DATE, LocalTime.of(9, 0), 2, 1, true);
        UUID p1 = patient(CLINIC, "+919876543210", "First", null, false);
        UUID p2 = patient(CLINIC, "+919123456780", "Second", null, false);
        UUID p3 = patient(CLINIC, "+919555555555", "Cancelled", null, false);
        UUID p4 = patient(CLINIC, "+919444444444", "Dental Patient", null, false);
        appointment(CLINIC, DOCTOR, p2, morning, 2,
                AppointmentStatus.CONFIRMED, AppointmentSource.WALK_IN);
        appointment(CLINIC, DOCTOR, p1, morning, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.WHATSAPP);
        appointment(CLINIC, DOCTOR, p3, morning, 3,
                AppointmentStatus.CANCELLED, AppointmentSource.WHATSAPP);
        appointment(CLINIC, OTHER_DOCTOR, p4, dental, 1,
                AppointmentStatus.BOOKED_EXPECTED, AppointmentSource.PORTAL);

        DayView view = service.dayView(RECEPTION, DATE, null);

        assertThat(view.date()).isEqualTo(DATE);
        assertThat(view.doctors()).hasSize(2);
        var drA = view.doctors().stream()
                .filter(d -> d.doctor().id().equals(DOCTOR)).findFirst().orElseThrow();
        assertThat(drA.windows()).hasSize(2);
        var morningDay = drA.windows().get(0);
        assertThat(morningDay.id()).isEqualTo(morning);
        assertThat(morningDay.capacity()).isEqualTo(4);
        assertThat(morningDay.bookedCount()).isEqualTo(3);
        assertThat(morningDay.seatsLeft()).isEqualTo(1);
        assertThat(morningDay.bookable()).isTrue();
        // Queue order, cancelled excluded.
        assertThat(morningDay.queue()).extracting(s -> s.patient().name())
                .containsExactly("First", "Second");
        var blockedDay = drA.windows().get(1);
        assertThat(blockedDay.id()).isEqualTo(blocked);
        assertThat(blockedDay.bookable()).isFalse();
        assertThat(blockedDay.queue()).isEmpty();
        // Doctor filter narrows the aggregation.
        assertThat(service.dayView(RECEPTION, DATE, OTHER_DOCTOR).doctors())
                .extracting(d -> d.doctor().name()).containsExactly("Dr B");
    }

    @Test
    void phoneNormalizationMatchesWhatsAppStorageForm() {
        assertThat(PortalAppointmentService.normalizePhone("9876543210"))
                .isEqualTo("+919876543210");
        assertThat(PortalAppointmentService.normalizePhone("098765 43210"))
                .isEqualTo("+919876543210");
        assertThat(PortalAppointmentService.normalizePhone("+91 98765-43210"))
                .isEqualTo("+919876543210");
        assertThat(PortalAppointmentService.normalizePhone("+1 415 555 0132"))
                .isEqualTo("+14155550132");
        assertThatThrownBy(() -> PortalAppointmentService.normalizePhone("12345"))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> PortalAppointmentService.normalizePhone(null))
                .isInstanceOf(PortalException.class);
    }

    // ---------- schema / seed / read helpers ----------

    private void createSchema() {
        jdbc.sql("""
                CREATE TABLE t_clinic_master (
                    id UUID PRIMARY KEY, name VARCHAR(150) NOT NULL,
                    wa_phone_number_id VARCHAR(64) NOT NULL,
                    wa_display_phone VARCHAR(20) NOT NULL,
                    timezone VARCHAR(50) NOT NULL DEFAULT 'Asia/Kolkata',
                    slot_duration_mins INT NOT NULL DEFAULT 15,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    name VARCHAR(150) NOT NULL, specialization VARCHAR(100),
                    is_active BOOLEAN NOT NULL DEFAULT TRUE)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_patient_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                    phone_e164 VARCHAR(20) NOT NULL, full_name VARCHAR(150),
                    name_source VARCHAR(30),
                    opted_out BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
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
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    patient_id UUID NOT NULL, slot_window_id UUID NOT NULL,
                    queue_position INT, expected_time_note VARCHAR(120),
                    status VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
                    source VARCHAR(20) NOT NULL DEFAULT 'WHATSAPP',
                    notes TEXT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_appointment_status
                        CHECK (status IN ('BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
                                          'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED',
                                          'NO_SHOW')),
                    CONSTRAINT chk_appointment_source
                        CHECK (source IN ('WHATSAPP', 'WALK_IN', 'PORTAL')))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_audit_event (
                    id UUID PRIMARY KEY,
                    seq BIGINT GENERATED ALWAYS AS IDENTITY,
                    clinic_id UUID NOT NULL, appointment_id UUID NOT NULL,
                    actor_user_id UUID NOT NULL, actor_name VARCHAR(150),
                    actor_role VARCHAR(20) NOT NULL, event_type VARCHAR(30) NOT NULL,
                    from_status VARCHAR(30), to_status VARCHAR(30), detail VARCHAR(300),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
    }

    private void clinic(UUID id, String name) {
        jdbc.sql("""
                        INSERT INTO t_clinic_master
                            (id, name, wa_phone_number_id, wa_display_phone)
                        VALUES (:id, :n, :pnid, '+919800000000')
                        """)
                .param("id", id).param("n", name).param("pnid", "pnid-" + id)
                .update();
    }

    private void doctor(UUID id, UUID clinicId, String name, String specialization) {
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name, specialization) "
                        + "VALUES (:id, :c, :n, :s)")
                .param("id", id).param("c", clinicId).param("n", name).param("s", specialization)
                .update();
    }

    private UUID patient(UUID clinicId, String phone, String name, String nameSource,
                         boolean optedOut) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_patient_master
                            (id, clinic_id, phone_e164, full_name, name_source, opted_out)
                        VALUES (:id, :c, :p, :n, :ns, :o)
                        """)
                .param("id", id).param("c", clinicId).param("p", phone).param("n", name)
                .param("ns", nameSource).param("o", optedOut)
                .update();
        return id;
    }

    private UUID window(UUID clinicId, UUID doctorId, LocalDate date, LocalTime start,
                        int capacity, int bookedCount, boolean bookable) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time,
                             end_time, capacity, booked_count, is_active, is_available, status)
                        VALUES (:id, :c, :d, :date, 'WINDOW', :start, :end, :capacity,
                                :booked, :active, :available, :status)
                        """)
                .param("id", id).param("c", clinicId).param("d", doctorId).param("date", date)
                .param("start", start).param("end", start.plusHours(1))
                .param("capacity", capacity).param("booked", bookedCount)
                .param("active", true).param("available", bookable)
                .param("status", bookable ? "AVAILABLE" : "BLOCKED")
                .update();
        return id;
    }

    private UUID appointment(UUID clinicId, UUID doctorId, UUID patientId, UUID windowId,
                             int queuePosition, AppointmentStatus status,
                             AppointmentSource source) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id,
                             queue_position, expected_time_note, status, source)
                        VALUES (:id, :c, :d, :p, :w, :q, 'Expected ~10:00 AM', :s, :source)
                        """)
                .param("id", id).param("c", clinicId).param("d", doctorId).param("p", patientId)
                .param("w", windowId).param("q", queuePosition).param("s", status.name())
                .param("source", source.name())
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

    private int appointmentCount() {
        return jdbc.sql("SELECT COUNT(*) FROM t_appointment_master")
                .query(Integer.class).single();
    }

    private int patientCount() {
        return jdbc.sql("SELECT COUNT(*) FROM t_patient_master")
                .query(Integer.class).single();
    }

    private int auditCount() {
        return jdbc.sql("SELECT COUNT(*) FROM t_appointment_audit_event")
                .query(Integer.class).single();
    }

    private String patientNameSource(String phone) {
        return jdbc.sql("SELECT name_source FROM t_patient_master WHERE phone_e164 = :p")
                .param("p", phone).query(String.class).single();
    }
}
