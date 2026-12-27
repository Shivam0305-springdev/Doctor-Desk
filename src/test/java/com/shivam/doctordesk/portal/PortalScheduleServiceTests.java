package com.shivam.doctordesk.portal;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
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
import com.shivam.doctordesk.booking.DailySlotGenerationService;
import com.shivam.doctordesk.booking.DoctorScheduleService;
import com.shivam.doctordesk.booking.ScheduleGenerationProperties;
import com.shivam.doctordesk.booking.ScheduleGenerationService;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalScheduleRepository;
import com.shivam.doctordesk.infrastructure.persistence.SlotWindowRepository;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicPatch;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorPatch;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorView;
import com.shivam.doctordesk.portal.PortalScheduleService.ImpactView;
import com.shivam.doctordesk.portal.PortalScheduleService.ScheduleCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.ScheduleView;
import com.shivam.doctordesk.portal.PortalScheduleService.SingleTemplateCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotChangeView;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotPatch;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotView;
import com.shivam.doctordesk.portal.PortalScheduleService.TemplateCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Portal doctor/schedule/slot management against H2 (PostgreSQL mode),
 * issue #35, wired through a real Spring transaction manager and the
 * real #32 generation stack: doctor onboarding to bookable slots,
 * consultMins capacity derivation, split-shift overlap validation,
 * effective dates, impact preview with booked windows kept, capacity
 * shrink below booked rejected, close-with-bookings acknowledgement,
 * manual override surviving generation, tenant isolation and
 * ADMIN/RECEPTION/DOCTOR role rules. Clinic-local "today" is fixed to
 * Monday 2026-12-28 (Asia/Kolkata). DDL mirrors migrations
 * V2/V5/V11/V16 for the columns these paths touch.
 */
class PortalScheduleServiceTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID OTHER_DOCTOR = UUID.randomUUID();
    private static final UUID FOREIGN_DOCTOR = UUID.randomUUID();
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 28);

    private static final ClinicPrincipal ADMIN = new ClinicPrincipal(
            UUID.randomUUID(), CLINIC, ClinicRole.ADMIN, null, "Asha Admin", null);
    private static final ClinicPrincipal RECEPTION = new ClinicPrincipal(
            UUID.randomUUID(), CLINIC, ClinicRole.RECEPTION, null, "Ritu Reception", null);
    private static final ClinicPrincipal DOCTOR_USER = new ClinicPrincipal(
            UUID.randomUUID(), CLINIC, ClinicRole.DOCTOR, DOCTOR, "Dr A", null);
    private static final ClinicPrincipal OTHER_CLINIC_ADMIN = new ClinicPrincipal(
            UUID.randomUUID(), OTHER_CLINIC, ClinicRole.ADMIN, null, "Other", null);

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    private JdbcClient jdbc;
    private AnnotationConfigApplicationContext context;
    private PortalScheduleService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:portal-schedule-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        clinic(CLINIC, "City Clinic", 20);
        clinic(OTHER_CLINIC, "Other Clinic", 15);
        doctor(DOCTOR, CLINIC, "Dr A", "General", 15);
        doctor(OTHER_DOCTOR, CLINIC, "Dr B", "Dental", 15);
        doctor(FOREIGN_DOCTOR, OTHER_CLINIC, "Dr Foreign", "General", 15);

        Clock clock = Clock.fixed(Instant.parse("2026-12-28T04:30:00Z"),
                ZoneId.of("Asia/Kolkata"));
        ClinicRepository clinics = new ClinicRepository(jdbc);
        DoctorScheduleRepository schedules = new DoctorScheduleRepository(jdbc);
        SlotWindowRepository slotWindows = new SlotWindowRepository(jdbc);
        DoctorUnavailabilityRepository unavailability =
                new DoctorUnavailabilityRepository(jdbc);
        DailySlotGenerationService daily = new DailySlotGenerationService(
                clinics, unavailability, slotWindows);
        ScheduleGenerationService generation = new ScheduleGenerationService(
                clinics, schedules, slotWindows, daily,
                new ScheduleGenerationProperties(true, 14), clock);
        DoctorScheduleService scheduleService =
                new DoctorScheduleService(clinics, schedules, generation);
        PortalScheduleRepository portal = new PortalScheduleRepository(jdbc);

        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class);
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(PortalScheduleService.class, () -> new PortalScheduleService(
                portal, clinics, schedules, scheduleService, generation, unavailability,
                clock));
        context.refresh();
        service = context.getBean(PortalScheduleService.class);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    // ---------- onboarding + derivation ----------

    @Test
    void onboardDoctorAndScheduleCreatesBookableSlotsWithDerivedCapacity() {
        // New doctor inherits the clinic slotDurationMins (20) as consultMins.
        DoctorView created = service.createDoctor(RECEPTION,
                new DoctorCommand("Dr New", "Paediatrics", null, null));
        assertThat(created.consultMins()).isEqualTo(20);
        assertThat(created.active()).isTrue();
        assertThat(created.specialisation()).isEqualTo("Paediatrics");

        ScheduleView schedule = service.replaceSchedule(RECEPTION, created.id(),
                new ScheduleCommand(15, null, null, List.of(
                        window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.MONDAY, "17:00", "19:00", 6),
                        window(DayOfWeek.TUESDAY, "10:00", "10:45", null))));

        assertThat(schedule.consultMins()).isEqualTo(15);
        assertThat(service.getDoctor(RECEPTION, created.id()).consultMins()).isEqualTo(15);
        // floor(60/15)=4 derived, explicit 6 kept, floor(45/15)=3 derived.
        assertThat(schedule.templates()).extracting(t -> t.windowCode() + ":" + t.capacity())
                .containsExactlyInAnyOrder("MON_1000_1100:4", "MON_1700_1900:6",
                        "TUE_1000_1045:3");
        assertThat(schedule.generation().created()).isPositive();

        List<SlotView> slots = service.listSlots(RECEPTION, created.id(), MONDAY,
                MONDAY.plusDays(7));
        assertThat(slots).extracting(s -> s.date() + " " + s.windowCode() + " cap="
                        + s.capacity() + " booked=" + s.bookedCount())
                .contains("2026-12-28 MON_1000_1100 cap=4 booked=0",
                        "2026-12-28 MON_1700_1900 cap=6 booked=0",
                        "2026-12-29 TUE_1000_1045 cap=3 booked=0",
                        "2027-01-04 MON_1000_1100 cap=4 booked=0");
        assertThat(slots).allMatch(SlotView::bookable);

        // Generation is idempotent: a manual re-run creates nothing new.
        assertThat(service.generate(RECEPTION, created.id(), null).created()).isZero();
        assertThat(service.listSlots(RECEPTION, created.id(), MONDAY, MONDAY.plusDays(7)))
                .hasSize(slots.size());
    }

    @Test
    void overlapValidationRejectsSplitShiftClashButAllowsAdjacentAndEffectiveDated() {
        assertThatThrownBy(() -> service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(
                        window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.MONDAY, "10:30", "11:30", null)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("overlaps");

        // Adjacent windows are fine.
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.MONDAY, "11:00", "12:00", null))));

        // Same time, disjoint effective ranges: a future capacity change.
        ScheduleView effectiveDated = service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(
                        new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                                MONDAY, MONDAY.plusDays(13), true),
                        new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), 8,
                                MONDAY.plusDays(14), null, true))));
        assertThat(effectiveDated.templates()).hasSize(2);

        // Duplicate code with overlapping effective dates is rejected.
        assertThatThrownBy(() -> service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(
                        new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                                MONDAY, null, true),
                        new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                                LocalTime.of(12, 0), LocalTime.of(13, 0), 4,
                                MONDAY, null, true)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("Duplicate");
    }

    @Test
    void windowShorterThanConsultMinsNeedsExplicitCapacity() {
        assertThatThrownBy(() -> service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(30, null, null, List.of(
                        window(DayOfWeek.MONDAY, "10:00", "10:20", null)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("derived capacity would be 0");

        ScheduleView saved = service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(30, null, null, List.of(
                        window(DayOfWeek.MONDAY, "10:00", "10:20", 1))));
        assertThat(saved.templates().get(0).capacity()).isEqualTo(1);
        assertThat(saved.templates().get(0).derivedCapacity()).isZero();
    }

    // ---------- impact preview / booked windows ----------

    @Test
    void previewShowsCancelledAndKeptBookedAndSaveKeepsBookedWindow() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        SlotView nextMonday = slotOn(DOCTOR, MONDAY.plusDays(7));
        bookSeat(nextMonday.id(), DOCTOR, "Rahul Sharma");

        ImpactView preview = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of()));
        assertThat(preview.keptBooked()).isEqualTo(1);
        assertThat(preview.cancelled()).isPositive();
        assertThat(preview.affectedBookings()).extracting(b -> b.patientName())
                .containsExactly("Rahul Sharma");
        assertThat(preview.affectedWindows())
                .anyMatch(w -> w.change().equals("KEPT_BOOKED")
                        && w.date().equals(MONDAY.plusDays(7)));
        // Preview mutated nothing.
        assertThat(slotOn(DOCTOR, MONDAY).status()).isEqualTo("AVAILABLE");

        ScheduleView saved = service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of()));
        assertThat(saved.warnings().toString()).contains("booked window");
        SlotView booked = slotOn(DOCTOR, MONDAY.plusDays(7));
        assertThat(booked.status()).isEqualTo("AVAILABLE");
        assertThat(booked.bookedCount()).isEqualTo(1);
        assertThat(slotOn(DOCTOR, MONDAY).status()).isEqualTo("CANCELLED");
        assertThat(service.getSchedule(RECEPTION, DOCTOR).templates()).isEmpty();
    }

    // ---------- slot patch ----------

    @Test
    void capacityShrinkBelowBookedRejectedAndCloseNeedsAcknowledgement() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        SlotView slot = slotOn(DOCTOR, MONDAY.plusDays(7));
        bookSeat(slot.id(), DOCTOR, "Rahul Sharma");
        bookSeat(slot.id(), DOCTOR, "Priya Nair");

        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(1, null, null, null)))
                .isInstanceOfSatisfying(PortalException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getMessage()).contains("below the booked count 2");
                });

        SlotChangeView shrunk = service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(2, null, null, null));
        assertThat(shrunk.slot().capacity()).isEqualTo(2);
        assertThat(shrunk.slot().seatsLeft()).isZero();
        assertThat(shrunk.warnings().toString()).contains("full");

        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, true, null, null)))
                .isInstanceOfSatisfying(PortalException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getMessage()).contains("acknowledgeBookings=true");
                });

        SlotChangeView closed = service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, true, true, null));
        assertThat(closed.slot().closed()).isTrue();
        assertThat(closed.slot().bookable()).isFalse();
        assertThat(closed.affectedBookings()).hasSize(2);
        // Bookings stand; generation does not reopen the manual override.
        service.generate(RECEPTION, DOCTOR, null);
        assertThat(slotOn(DOCTOR, MONDAY.plusDays(7)).closed()).isTrue();
        assertThat(slotOn(DOCTOR, MONDAY.plusDays(7)).bookedCount()).isEqualTo(2);
    }

    @Test
    void manualOverrideSurvivesGenerationAndResetRestoresTemplate() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        SlotView slot = slotOn(DOCTOR, MONDAY.plusDays(7));

        service.patchSlot(RECEPTION, slot.id(), new SlotPatch(2, null, null, null));
        service.generate(RECEPTION, DOCTOR, null);
        assertThat(slotOn(DOCTOR, MONDAY.plusDays(7)).capacity()).isEqualTo(2);

        service.patchSlot(RECEPTION, slot.id(), new SlotPatch(null, true, null, null));
        service.generate(RECEPTION, DOCTOR, null);
        assertThat(slotOn(DOCTOR, MONDAY.plusDays(7)).closed()).isTrue();

        SlotChangeView reset = service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, null, null, true));
        assertThat(reset.slot().manualOverride()).isFalse();
        assertThat(reset.slot().capacity()).isEqualTo(4);
        assertThat(reset.slot().bookable()).isTrue();
    }

    // ---------- tenant isolation + roles ----------

    @Test
    void tenantIsolationHidesOtherClinicDoctorsAndSlots() {
        service.replaceSchedule(OTHER_CLINIC_ADMIN, FOREIGN_DOCTOR,
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        UUID foreignSlot = service.listSlots(OTHER_CLINIC_ADMIN, FOREIGN_DOCTOR,
                MONDAY, MONDAY).get(0).id();

        assertThat(service.listDoctors(RECEPTION, false))
                .extracting(DoctorView::id).doesNotContain(FOREIGN_DOCTOR);
        assertThatThrownBy(() -> service.getDoctor(RECEPTION, FOREIGN_DOCTOR))
                .isInstanceOfSatisfying(PortalException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.getSchedule(RECEPTION, FOREIGN_DOCTOR))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.listSlots(RECEPTION, FOREIGN_DOCTOR, null, null))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, foreignSlot,
                new SlotPatch(2, null, null, null)))
                .isInstanceOfSatisfying(PortalException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(service.listSlots(RECEPTION, null, MONDAY, MONDAY))
                .extracting(SlotView::doctorId).doesNotContain(FOREIGN_DOCTOR);
    }

    @Test
    void doctorRoleManagesOnlyOwnScheduleAndSlots() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        service.replaceSchedule(RECEPTION, OTHER_DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        SlotView otherSlot = slotOn(OTHER_DOCTOR, MONDAY);

        assertThat(service.listDoctors(DOCTOR_USER, false))
                .extracting(DoctorView::id).containsExactly(DOCTOR);
        assertThat(service.getSchedule(DOCTOR_USER, DOCTOR).templates()).hasSize(1);
        assertThat(service.listSlots(DOCTOR_USER, null, MONDAY, MONDAY))
                .extracting(SlotView::doctorId).containsOnly(DOCTOR);

        assertThatThrownBy(() -> service.getDoctor(DOCTOR_USER, OTHER_DOCTOR))
                .isInstanceOfSatisfying(AuthException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> service.replaceSchedule(DOCTOR_USER, OTHER_DOCTOR,
                new ScheduleCommand(null, null, null, List.of())))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.listSlots(DOCTOR_USER, OTHER_DOCTOR, null, null))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.patchSlot(DOCTOR_USER, otherSlot.id(),
                new SlotPatch(2, null, null, null)))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.createDoctor(DOCTOR_USER,
                new DoctorCommand("Dr X", null, null, null)))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.deleteDoctor(DOCTOR_USER, DOCTOR))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.updateDoctor(DOCTOR_USER, DOCTOR,
                new DoctorPatch(null, null, null, false)))
                .isInstanceOf(AuthException.class);
        // Own schedule edit works.
        service.replaceSchedule(DOCTOR_USER, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.MONDAY, "17:00", "18:00", null))));
        assertThat(service.getSchedule(DOCTOR_USER, DOCTOR).templates()).hasSize(2);
    }

    @Test
    void clinicSettingsAdminOnlyAndDriveNewDoctorDefault() {
        assertThat(service.getClinic(RECEPTION).slotDurationMins()).isEqualTo(20);
        assertThatThrownBy(() -> service.patchClinic(RECEPTION,
                new ClinicPatch(null, 10))).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.patchClinic(DOCTOR_USER,
                new ClinicPatch(null, 10))).isInstanceOf(AuthException.class);

        assertThat(service.patchClinic(ADMIN, new ClinicPatch(null, 10))
                .slotDurationMins()).isEqualTo(10);
        DoctorView created = service.createDoctor(ADMIN,
                new DoctorCommand("Dr Ten", null, null, null));
        assertThat(created.consultMins()).isEqualTo(10);
    }

    // ---------- doctor lifecycle + granular templates + generate ----------

    @Test
    void deactivateCancelsUnbookedKeepsBookedAndReactivateRegenerates() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        bookSeat(slotOn(DOCTOR, MONDAY.plusDays(7)).id(), DOCTOR, "Rahul Sharma");

        DoctorView deactivated = service.deleteDoctor(RECEPTION, DOCTOR);
        assertThat(deactivated.active()).isFalse();
        assertThat(deactivated.warnings().toString()).contains("live booking");
        assertThat(slotOn(DOCTOR, MONDAY).status()).isEqualTo("CANCELLED");
        assertThat(slotOn(DOCTOR, MONDAY.plusDays(7)).bookedCount()).isEqualTo(1);
        assertThat(slotOn(DOCTOR, MONDAY.plusDays(7)).status()).isEqualTo("AVAILABLE");

        DoctorView reactivated = service.updateDoctor(RECEPTION, DOCTOR,
                new DoctorPatch(null, null, null, true));
        assertThat(reactivated.active()).isTrue();
        assertThat(slotOn(DOCTOR, MONDAY).bookable()).isTrue();
    }

    @Test
    void granularTemplateCrudValidatesOverlap() {
        var created = service.createTemplate(RECEPTION, DOCTOR,
                new SingleTemplateCommand(null, DayOfWeek.MONDAY, null,
                        LocalTime.of(10, 0), LocalTime.of(11, 0), null, null, null, null));
        assertThat(created.template().capacity()).isEqualTo(4);
        assertThat(slotOn(DOCTOR, MONDAY).bookable()).isTrue();

        assertThatThrownBy(() -> service.createTemplate(RECEPTION, DOCTOR,
                new SingleTemplateCommand(null, DayOfWeek.MONDAY, null,
                        LocalTime.of(10, 30), LocalTime.of(11, 30), null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlaps");

        var updated = service.updateTemplate(RECEPTION, DOCTOR, created.template().id(),
                new SingleTemplateCommand(null, null, null, null, null, 8, null, null, null));
        assertThat(updated.template().capacity()).isEqualTo(8);
        assertThat(slotOn(DOCTOR, MONDAY).capacity()).isEqualTo(8);

        service.deleteTemplate(RECEPTION, DOCTOR, created.template().id());
        assertThat(slotOn(DOCTOR, MONDAY).status()).isEqualTo("CANCELLED");
    }

    @Test
    void generateWithExplicitHorizonIsIdempotent() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        // Default horizon 14 covers Mondays 28 Dec, 4 Jan, 11 Jan.
        assertThat(service.listSlots(RECEPTION, DOCTOR, MONDAY, MONDAY.plusDays(28)))
                .hasSize(3);
        var generated = service.generate(RECEPTION, DOCTOR, 21);
        assertThat(generated.created()).isEqualTo(1);
        assertThat(service.listSlots(RECEPTION, DOCTOR, MONDAY, MONDAY.plusDays(28)))
                .hasSize(4);
        assertThat(service.generate(RECEPTION, DOCTOR, 21).created()).isZero();
    }

    // ---------- validation / branch coverage (issue #35 follow-up) ----------

    @Test
    void clinicPatchValidationNameOnlyAndBothFields() {
        assertThatThrownBy(() -> service.patchClinic(ADMIN, new ClinicPatch(null, null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("Nothing to update");
        assertThatThrownBy(() -> service.patchClinic(ADMIN, new ClinicPatch(null, 0)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("slotDurationMins must be between 1 and 240");
        assertThatThrownBy(() -> service.patchClinic(ADMIN, new ClinicPatch(null, 241)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.patchClinic(ADMIN, new ClinicPatch("  ", null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("Clinic name must be 1-150");
        assertThatThrownBy(() -> service.patchClinic(ADMIN,
                new ClinicPatch("x".repeat(151), null)))
                .isInstanceOf(PortalException.class);

        // Name-only patch trims and leaves the slot length alone.
        var renamed = service.patchClinic(ADMIN, new ClinicPatch("  City Care  ", null));
        assertThat(renamed.name()).isEqualTo("City Care");
        assertThat(renamed.slotDurationMins()).isEqualTo(20);
        // Both fields together.
        var both = service.patchClinic(ADMIN, new ClinicPatch("City Care Plus", 12));
        assertThat(both.name()).isEqualTo("City Care Plus");
        assertThat(both.slotDurationMins()).isEqualTo(12);
        assertThat(both.timezone()).isEqualTo("Asia/Kolkata");
        assertThat(both.displayPhone()).isNotBlank();
    }

    @Test
    void createDoctorExplicitValuesInactiveAndValidation() {
        DoctorView explicit = service.createDoctor(ADMIN,
                new DoctorCommand("  Dr Explicit  ", "  Cardiology ", 25, false));
        assertThat(explicit.name()).isEqualTo("Dr Explicit");
        assertThat(explicit.specialization()).isEqualTo("Cardiology");
        assertThat(explicit.consultMins()).isEqualTo(25);
        assertThat(explicit.active()).isFalse();

        // Blank specialization is stored as null; active defaults to true.
        DoctorView blankSpec = service.createDoctor(ADMIN,
                new DoctorCommand("Dr Blank", "   ", null, true));
        assertThat(blankSpec.specialization()).isNull();
        assertThat(blankSpec.active()).isTrue();

        assertThatThrownBy(() -> service.createDoctor(ADMIN,
                new DoctorCommand(null, null, null, null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("Doctor name");
        assertThatThrownBy(() -> service.createDoctor(ADMIN,
                new DoctorCommand("x".repeat(151), null, null, null)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.createDoctor(ADMIN,
                new DoctorCommand("Dr Bad", "y".repeat(101), null, null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("specialization must be at most 100");
        assertThatThrownBy(() -> service.createDoctor(ADMIN,
                new DoctorCommand("Dr Bad", null, 0, null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("consultMins must be between 1 and 240");
        assertThatThrownBy(() -> service.createDoctor(ADMIN,
                new DoctorCommand("Dr Bad", null, 241, null)))
                .isInstanceOf(PortalException.class);
    }

    @Test
    void updateDoctorPartialFieldsConsultWarningAndSelfEdit() {
        // Every field sent, active unchanged: consult change is warned about.
        DoctorView updated = service.updateDoctor(RECEPTION, DOCTOR,
                new DoctorPatch(" Dr A Renamed ", "Internal Medicine", 30, true));
        assertThat(updated.name()).isEqualTo("Dr A Renamed");
        assertThat(updated.specialization()).isEqualTo("Internal Medicine");
        assertThat(updated.consultMins()).isEqualTo(30);
        assertThat(updated.active()).isTrue();
        assertThat(updated.warnings().toString()).contains("consultMins changed to 30");

        // Blank specialization clears it; omitted fields keep current values.
        DoctorView cleared = service.updateDoctor(RECEPTION, DOCTOR,
                new DoctorPatch(null, "  ", null, null));
        assertThat(cleared.name()).isEqualTo("Dr A Renamed");
        assertThat(cleared.specialization()).isNull();
        assertThat(cleared.consultMins()).isEqualTo(30);
        assertThat(cleared.warnings()).isEmpty();

        // A doctor may edit their own profile, and re-sending the current
        // active value is not an activate/deactivate attempt.
        DoctorView self = service.updateDoctor(DOCTOR_USER, DOCTOR,
                new DoctorPatch("Dr Self", null, 20, true));
        assertThat(self.name()).isEqualTo("Dr Self");
        assertThat(self.consultMins()).isEqualTo(20);

        assertThatThrownBy(() -> service.updateDoctor(RECEPTION, DOCTOR,
                new DoctorPatch("", null, null, null)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.updateDoctor(RECEPTION, DOCTOR,
                new DoctorPatch(null, null, 0, null)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.getDoctor(RECEPTION, null))
                .isInstanceOfSatisfying(PortalException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.getDoctor(RECEPTION, UUID.randomUUID()))
                .isInstanceOf(PortalException.class);
    }

    @Test
    void deleteInactiveDoctorAndDeactivateWithoutBookings() {
        DoctorView inactive = service.createDoctor(ADMIN,
                new DoctorCommand("Dr Inactive", null, null, false));
        DoctorView deleted = service.deleteDoctor(RECEPTION, inactive.id());
        assertThat(deleted.active()).isFalse();
        assertThat(deleted.warnings()).containsExactly("Doctor is already inactive.");

        // Active-only listing hides inactive doctors.
        assertThat(service.listDoctors(RECEPTION, true))
                .extracting(DoctorView::id).doesNotContain(inactive.id());
        assertThat(service.listDoctors(RECEPTION, false))
                .extracting(DoctorView::id).contains(inactive.id());

        // Deactivating with no live bookings warns only about cancellation.
        service.replaceSchedule(RECEPTION, OTHER_DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        DoctorView deactivated = service.deleteDoctor(RECEPTION, OTHER_DOCTOR);
        assertThat(deactivated.warnings().toString())
                .contains("generated unbooked future windows were cancelled")
                .doesNotContain("live booking(s) from today");
    }

    @Test
    void scheduleValidationBranches() {
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR, null))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("templates is required");
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, null)))
                .isInstanceOf(PortalException.class);

        // Each missing template field is rejected.
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, null, null, LocalTime.of(10, 0), LocalTime.of(11, 0),
                        null, null, null, null)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("dayOfWeek, startTime and endTime");
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, null, null, LocalTime.of(11, 0),
                        null, null, null, null)))))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, null, LocalTime.of(10, 0), null,
                        null, null, null, null)))))
                .isInstanceOf(PortalException.class);

        // Start must be strictly before end (equal and reversed).
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "10:00", "10:00", null)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("must start before it ends");
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "11:00", "10:00", null)))))
                .isInstanceOf(PortalException.class);

        // Over-long window code and non-positive capacity.
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "x".repeat(31), LocalTime.of(10, 0),
                        LocalTime.of(11, 0), null, null, null, null)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("windowCode must be 1-30");
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", 0)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("must be at least 1");
        assertThatThrownBy(() -> service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, null, LocalTime.of(10, 0),
                        LocalTime.of(11, 0), null, MONDAY.plusDays(7), MONDAY, null)))))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("is before effectiveFrom");

        // Blank code derives; inactive windows may overlap active ones;
        // same time on different days is fine.
        ScheduleView saved = service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(
                        new TemplateCommand(null, DayOfWeek.MONDAY, "  ",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), null,
                                null, null, null),
                        new TemplateCommand(null, DayOfWeek.MONDAY, "RETIRED",
                                LocalTime.of(10, 30), LocalTime.of(11, 30), null,
                                null, null, false),
                        window(DayOfWeek.TUESDAY, "10:00", "11:00", null))));
        assertThat(saved.templates()).extracting(t -> t.windowCode())
                .containsExactlyInAnyOrder("MON_1000_1100", "TUE_1000_1100");

        // Disjoint effective ranges with both ends set may reuse a time.
        service.previewSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(
                        new TemplateCommand(null, DayOfWeek.MONDAY, "EARLY",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                                MONDAY, MONDAY.plusDays(6), true),
                        new TemplateCommand(null, DayOfWeek.MONDAY, "LATE",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                                MONDAY.plusDays(7), MONDAY.plusDays(13), true))));
    }

    @Test
    void scheduleLevelEffectiveDatesAndTemplateOverride() {
        ScheduleView saved = service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, MONDAY.plusDays(7), MONDAY.plusDays(20), List.of(
                        window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        new TemplateCommand(null, DayOfWeek.TUESDAY, null,
                                LocalTime.of(10, 0), LocalTime.of(11, 0), null,
                                MONDAY, null, null))));
        var monday = saved.templates().stream()
                .filter(t -> t.dayOfWeek() == DayOfWeek.MONDAY).findFirst().orElseThrow();
        assertThat(monday.effectiveFrom()).isEqualTo(MONDAY.plusDays(7));
        assertThat(monday.effectiveTo()).isEqualTo(MONDAY.plusDays(20));
        var tuesday = saved.templates().stream()
                .filter(t -> t.dayOfWeek() == DayOfWeek.TUESDAY).findFirst().orElseThrow();
        // Template-level dates win over schedule-level ones; an omitted
        // template effectiveTo still falls back to the schedule-level one.
        assertThat(tuesday.effectiveFrom()).isEqualTo(MONDAY);
        assertThat(tuesday.effectiveTo()).isEqualTo(MONDAY.plusDays(20));
    }

    @Test
    void granularTemplateExplicitFieldsConsultRederiveAndOwnership() {
        // Create with a new consultMins (persisted), explicit code/dates.
        var created = service.createTemplate(RECEPTION, DOCTOR,
                new SingleTemplateCommand(20, DayOfWeek.MONDAY, "MORNING",
                        LocalTime.of(10, 0), LocalTime.of(11, 0), null,
                        MONDAY, MONDAY.plusDays(30), true));
        assertThat(created.template().capacity()).isEqualTo(3); // floor(60/20)
        assertThat(service.getDoctor(RECEPTION, DOCTOR).consultMins()).isEqualTo(20);
        assertThat(created.warnings()).isEmpty();

        // Update with every field explicit.
        var updated = service.updateTemplate(RECEPTION, DOCTOR, created.template().id(),
                new SingleTemplateCommand(null, DayOfWeek.MONDAY, "MIDDAY",
                        LocalTime.of(12, 0), LocalTime.of(13, 0), 5,
                        MONDAY, MONDAY.plusDays(30), true));
        assertThat(updated.template().windowCode()).isEqualTo("MIDDAY");
        assertThat(updated.template().capacity()).isEqualTo(5);

        // Sending only a new consultMins re-derives capacity from it.
        var rederived = service.updateTemplate(RECEPTION, DOCTOR, created.template().id(),
                new SingleTemplateCommand(30, null, null, null, null, null, null, null, null));
        assertThat(rederived.template().capacity()).isEqualTo(2); // floor(60/30)
        assertThat(service.getDoctor(RECEPTION, DOCTOR).consultMins()).isEqualTo(30);

        // A template of another doctor (or a random id) answers 404 here.
        var other = service.createTemplate(RECEPTION, OTHER_DOCTOR,
                new SingleTemplateCommand(null, DayOfWeek.MONDAY, null,
                        LocalTime.of(10, 0), LocalTime.of(11, 0), null, null, null, null));
        assertThatThrownBy(() -> service.updateTemplate(RECEPTION, DOCTOR,
                other.template().id(),
                new SingleTemplateCommand(null, null, null, null, null, 9, null, null, null)))
                .isInstanceOfSatisfying(PortalException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.deleteTemplate(RECEPTION, DOCTOR,
                other.template().id()))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.deleteTemplate(RECEPTION, DOCTOR,
                UUID.randomUUID()))
                .isInstanceOf(PortalException.class);

        // Booked windows in the horizon are warned about on template change.
        bookSeat(slotOn(DOCTOR, MONDAY).id(), DOCTOR, "Rahul Sharma");
        var warned = service.updateTemplate(RECEPTION, DOCTOR, created.template().id(),
                new SingleTemplateCommand(null, null, null, null, null, 6, null, null, null));
        assertThat(warned.warnings().toString()).contains("live booking(s)");
    }

    @Test
    void listSlotsDefaultsAndRangeValidation() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        // Null from/to default to clinic today through the horizon.
        assertThat(service.listSlots(RECEPTION, DOCTOR, null, null)).hasSize(3);
        assertThat(service.listSlots(RECEPTION, null, null, null)).isNotEmpty();
        // Exactly 62 days is allowed.
        assertThat(service.listSlots(RECEPTION, DOCTOR, MONDAY, MONDAY.plusDays(62)))
                .isNotEmpty();

        assertThatThrownBy(() -> service.listSlots(RECEPTION, DOCTOR,
                MONDAY.plusDays(7), MONDAY))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("is before from");
        assertThatThrownBy(() -> service.listSlots(RECEPTION, DOCTOR,
                MONDAY, MONDAY.plusDays(63)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("at most 62 days");
    }

    @Test
    void slotPatchValidationPastAndAlreadyStates() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        SlotView slot = slotOn(DOCTOR, MONDAY.plusDays(7));

        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, null, null, null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("Nothing to update");
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, null, null, false)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(3, null, null, true)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("cannot be combined");
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, true, null, true)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(0, null, null, null)))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("capacity must be at least 1");
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, UUID.randomUUID(),
                new SlotPatch(2, null, null, null)))
                .isInstanceOfSatisfying(PortalException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));

        // Already open / close unbooked / already closed / reopen.
        assertThat(service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, false, null, null)).warnings().toString())
                .contains("already open");
        SlotChangeView closed = service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, true, null, null));
        assertThat(closed.warnings().toString()).contains("Window closed:");
        assertThat(service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, true, null, null)).warnings().toString())
                .contains("already closed");
        SlotChangeView reopened = service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, false, null, null));
        assertThat(reopened.slot().bookable()).isTrue();
        assertThat(reopened.warnings().toString()).contains("Window reopened");

        // Capacity growth with a live booking leaves the booking unaffected.
        bookSeat(slot.id(), DOCTOR, "Rahul Sharma");
        SlotChangeView grown = service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(6, null, null, null));
        assertThat(grown.slot().capacity()).isEqualTo(6);
        assertThat(grown.warnings().toString()).contains("unaffected");

        // A past window can no longer be changed.
        SlotView today = slotOn(DOCTOR, MONDAY);
        jdbc.sql("UPDATE t_slot_windows SET slot_date = :d WHERE id = :id")
                .param("d", MONDAY.minusDays(1)).param("id", today.id()).update();
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, today.id(),
                new SlotPatch(2, null, null, null)))
                .isInstanceOfSatisfying(PortalException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getMessage()).contains("in the past");
                });
    }

    @Test
    void slotResetBranchesAvailableBookedAndUnavailable() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));

        // Reset an available capacity override: override cleared, reconciled.
        SlotView first = slotOn(DOCTOR, MONDAY);
        service.patchSlot(RECEPTION, first.id(), new SlotPatch(2, null, null, null));
        SlotChangeView resetAvailable = service.patchSlot(RECEPTION, first.id(),
                new SlotPatch(null, null, null, true));
        assertThat(resetAvailable.slot().manualOverride()).isFalse();
        assertThat(resetAvailable.slot().capacity()).isEqualTo(4);

        // Reset a booked, staff-closed window: bookings stand, listed back.
        SlotView booked = slotOn(DOCTOR, MONDAY.plusDays(7));
        bookSeat(booked.id(), DOCTOR, "Rahul Sharma");
        service.patchSlot(RECEPTION, booked.id(), new SlotPatch(null, true, true, null));
        SlotChangeView resetBooked = service.patchSlot(RECEPTION, booked.id(),
                new SlotPatch(null, null, null, true));
        assertThat(resetBooked.affectedBookings()).hasSize(1);
        assertThat(resetBooked.warnings().toString()).contains("Manual override cleared");

        // Reset under an open unavailability: stays blocked, warned.
        SlotView third = slotOn(DOCTOR, MONDAY.plusDays(14));
        service.patchSlot(RECEPTION, third.id(), new SlotPatch(null, true, null, null));
        unavailability(DOCTOR, MONDAY.plusDays(14), null, null);
        SlotChangeView resetBlocked = service.patchSlot(RECEPTION, third.id(),
                new SlotPatch(null, null, null, true));
        assertThat(resetBlocked.warnings().toString()).contains("stays blocked");
        // Reopening under the same unavailability is a conflict.
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, third.id(),
                new SlotPatch(null, false, null, null)))
                .isInstanceOfSatisfying(PortalException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getMessage()).contains("unavailability");
                });
    }

    @Test
    void slotReopenBlockedForInactiveDoctor() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        SlotView slot = slotOn(DOCTOR, MONDAY.plusDays(7));
        service.patchSlot(RECEPTION, slot.id(), new SlotPatch(null, true, null, null));
        service.deleteDoctor(RECEPTION, DOCTOR);
        assertThatThrownBy(() -> service.patchSlot(RECEPTION, slot.id(),
                new SlotPatch(null, false, null, null)))
                .isInstanceOfSatisfying(PortalException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getMessage()).contains("Doctor is inactive");
                });
    }

    @Test
    void generateBranchesAndHorizonValidation() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));

        assertThatThrownBy(() -> service.generate(RECEPTION, DOCTOR, 0))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("horizonDays must be between 1 and 90");
        assertThatThrownBy(() -> service.generate(RECEPTION, DOCTOR, 91))
                .isInstanceOf(PortalException.class);
        assertThat(service.generate(RECEPTION, DOCTOR, 1).horizonDays()).isEqualTo(1);

        // Whole-clinic generation when no doctor is named.
        var clinicWide = service.generate(RECEPTION, null, null);
        assertThat(clinicWide.clinicId()).isEqualTo(CLINIC);
        assertThat(clinicWide.doctorId()).isNull();

        // A DOCTOR user generates only their own, named or not.
        assertThat(service.generate(DOCTOR_USER, null, null).doctorId()).isEqualTo(DOCTOR);
        assertThat(service.generate(DOCTOR_USER, DOCTOR, 7).doctorId()).isEqualTo(DOCTOR);
        assertThatThrownBy(() -> service.generate(DOCTOR_USER, OTHER_DOCTOR, null))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.generate(RECEPTION, FOREIGN_DOCTOR, null))
                .isInstanceOf(PortalException.class);
    }

    @Test
    void impactCreatedUpdatedUnchangedManualAndBlocked() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                        LocalTime.of(10, 0), LocalTime.of(11, 0), 4, null, null, null))));

        // Identical proposal: everything unchanged.
        ImpactView same = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 4, null, null, null))));
        assertThat(same.unchanged()).isEqualTo(3);
        assertThat(same.created()).isZero();
        assertThat(same.affectedWindows()).isEmpty();

        // Capacity, start and end changes each count as UPDATED.
        for (TemplateCommand proposal : List.of(
                new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                        LocalTime.of(10, 0), LocalTime.of(11, 0), 8, null, null, null),
                new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                        LocalTime.of(9, 0), LocalTime.of(11, 0), 4, null, null, null),
                new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                        LocalTime.of(10, 0), LocalTime.of(12, 0), 4, null, null, null))) {
            ImpactView updated = service.previewSchedule(RECEPTION, DOCTOR,
                    new ScheduleCommand(null, null, null, List.of(proposal)));
            assertThat(updated.updated()).isEqualTo(3);
            assertThat(updated.affectedWindows())
                    .allMatch(w -> w.change().equals("UPDATED")
                            && w.proposedCapacity() != null);
        }

        // A brand-new window code counts as CREATED (old one cancelled).
        ImpactView created = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "17:00", "18:00", null))));
        assertThat(created.created()).isEqualTo(3);
        assertThat(created.cancelled()).isEqualTo(3);

        // Manual override differing from the proposal is kept; matching
        // the proposal counts as unchanged.
        SlotView manual = slotOn(DOCTOR, MONDAY.plusDays(7));
        service.patchSlot(RECEPTION, manual.id(), new SlotPatch(2, null, null, null));
        ImpactView keptManual = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 8, null, null, null))));
        assertThat(keptManual.keptManualOverride()).isEqualTo(1);
        assertThat(keptManual.warnings().toString()).contains("manually overridden");
        ImpactView manualSame = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 2, null, null, null))));
        assertThat(manualSame.keptManualOverride()).isZero();

        // Removing the schedule keeps the manual window, cancels the rest.
        ImpactView removed = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of()));
        assertThat(removed.keptManualOverride()).isEqualTo(1);
        assertThat(removed.cancelled()).isEqualTo(2);

        // A blocked (not manual, not booked) window is KEPT_BLOCKED, and
        // an already-cancelled window removed from the schedule is unchanged.
        SlotView blocked = slotOn(DOCTOR, MONDAY);
        jdbc.sql("UPDATE t_slot_windows SET status = 'BLOCKED', is_available = FALSE, "
                        + "is_active = FALSE WHERE id = :id")
                .param("id", blocked.id()).update();
        ImpactView keptBlocked = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 4, null, null, null))));
        assertThat(keptBlocked.affectedWindows())
                .anyMatch(w -> w.change().equals("KEPT_BLOCKED"));
        jdbc.sql("UPDATE t_slot_windows SET status = 'UNAVAILABLE' WHERE id = :id")
                .param("id", blocked.id()).update();
        assertThat(service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 4, null, null, null))))
                .affectedWindows()).anyMatch(w -> w.change().equals("KEPT_BLOCKED"));
        jdbc.sql("UPDATE t_slot_windows SET status = 'CANCELLED' WHERE id = :id")
                .param("id", blocked.id()).update();
        ImpactView removedCancelled = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of()));
        assertThat(removedCancelled.unchanged()).isPositive();

        // A walk-in window with no template is left out of the preview.
        insertSlot(DOCTOR, MONDAY, "WALKIN", "08:00", "09:00");
        ImpactView walkIn = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of()));
        assertThat(walkIn.affectedWindows())
                .noneMatch(w -> w.windowCode().equals("WALKIN"));
    }

    @Test
    void impactBookedDifferingAndBookedUnchanged() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(new TemplateCommand(null, DayOfWeek.MONDAY, "MORNING",
                        LocalTime.of(10, 0), LocalTime.of(11, 0), 4, null, null, null))));
        bookSeat(slotOn(DOCTOR, MONDAY.plusDays(7)).id(), DOCTOR, "Rahul Sharma");

        ImpactView differing = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 8, null, null, null))));
        assertThat(differing.keptBooked()).isEqualTo(1);
        assertThat(differing.affectedBookings()).hasSize(1);
        assertThat(differing.warnings().toString()).contains("booked window");

        ImpactView same = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(new TemplateCommand(
                        null, DayOfWeek.MONDAY, "MORNING", LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 4, null, null, null))));
        assertThat(same.keptBooked()).isZero();
        assertThat(same.unchanged()).isEqualTo(3);
    }

    @Test
    void impactHolidayAndUnavailability() {
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.TUESDAY, "10:00", "11:00", null))));
        bookSeat(slotOn(DOCTOR, MONDAY.plusDays(7)).id(), DOCTOR, "Rahul Sharma");
        holiday(MONDAY);                 // unbooked generated window: cancelled
        holiday(MONDAY.plusDays(7));     // booked window: kept
        // Manual override on a holiday: neither cancelled nor booked-kept.
        SlotView manual = slotOn(DOCTOR, MONDAY.plusDays(14));
        service.patchSlot(RECEPTION, manual.id(), new SlotPatch(2, null, null, null));
        holiday(MONDAY.plusDays(14));
        // Full-day unavailability on a Tuesday; a non-overlapping partial
        // record on the next Tuesday must not skip that window.
        unavailability(DOCTOR, MONDAY.plusDays(1), null, null);
        unavailability(DOCTOR, MONDAY.plusDays(8),
                LocalTime.of(12, 0), LocalTime.of(13, 0));

        ImpactView preview = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(
                        window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.TUESDAY, "10:00", "11:00", null))));
        assertThat(preview.skippedHoliday()).isEqualTo(3);
        assertThat(preview.skippedUnavailable()).isEqualTo(1);
        assertThat(preview.keptBooked()).isEqualTo(1);
        assertThat(preview.affectedWindows())
                .anyMatch(w -> w.change().equals("CANCELLED")
                        && w.detail().contains("Clinic holiday"))
                .anyMatch(w -> w.change().equals("KEPT_BOOKED")
                        && w.detail().contains("Clinic holiday"))
                .anyMatch(w -> w.change().equals("CANCELLED")
                        && w.detail().contains("Doctor unavailable"));
        assertThat(preview.affectedBookings()).hasSize(1);
    }

    @Test
    void impactForInactiveDoctorAndReplaceWarnings() {
        // Schedule saved for an inactive doctor generates nothing yet.
        DoctorView inactive = service.createDoctor(ADMIN,
                new DoctorCommand("Dr Later", null, null, false));
        ImpactView preview = service.previewSchedule(RECEPTION, inactive.id(),
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        assertThat(preview.created()).isZero();
        assertThat(preview.warnings().toString()).contains("Doctor is inactive");

        ScheduleView saved = service.replaceSchedule(RECEPTION, inactive.id(),
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        assertThat(saved.templates()).hasSize(1);
        assertThat(saved.warnings().toString()).contains("Doctor is inactive");
        assertThat(service.listSlots(RECEPTION, inactive.id(), MONDAY, MONDAY.plusDays(14)))
                .noneMatch(SlotView::bookable);

        // Dropping a template from the submitted schedule warns about it.
        service.replaceSchedule(RECEPTION, DOCTOR, new ScheduleCommand(null, null, null,
                List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null),
                        window(DayOfWeek.TUESDAY, "10:00", "11:00", null))));
        ScheduleView trimmed = service.replaceSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null,
                        List.of(window(DayOfWeek.MONDAY, "10:00", "11:00", null))));
        assertThat(trimmed.warnings().toString())
                .contains("not in the submitted schedule were deactivated");
    }

    @Test
    void impactEffectiveWindowAndInactiveSpec() {
        // A spec effective only after the horizon, an expired spec and an
        // inactive spec desire no windows inside the horizon.
        ImpactView preview = service.previewSchedule(RECEPTION, DOCTOR,
                new ScheduleCommand(null, null, null, List.of(
                        new TemplateCommand(null, DayOfWeek.MONDAY, "FUTURE",
                                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                                MONDAY.plusDays(21), null, true),
                        new TemplateCommand(null, DayOfWeek.MONDAY, "EXPIRED",
                                LocalTime.of(12, 0), LocalTime.of(13, 0), 4,
                                MONDAY.minusDays(14), MONDAY.minusDays(1), true),
                        new TemplateCommand(null, DayOfWeek.MONDAY, "OFF",
                                LocalTime.of(14, 0), LocalTime.of(15, 0), 4,
                                MONDAY, null, false))));
        assertThat(preview.created()).isZero();
        assertThat(preview.affectedWindows()).isEmpty();
    }

    @Test
    void deriveCapacityGuardsNonPositiveConsult() {
        assertThat(PortalScheduleService.deriveCapacity(
                LocalTime.of(10, 0), LocalTime.of(11, 0), 0)).isZero();
        assertThat(PortalScheduleService.deriveCapacity(
                LocalTime.of(10, 0), LocalTime.of(11, 0), -5)).isZero();
        assertThat(PortalScheduleService.deriveCapacity(
                LocalTime.of(10, 0), LocalTime.of(11, 0), 15)).isEqualTo(4);
    }

    private void holiday(LocalDate date) {
        jdbc.sql("INSERT INTO t_clinic_holiday (id, clinic_id, holiday_date, name) "
                        + "VALUES (:id, :c, :d, 'Holiday')")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", date)
                .update();
    }

    private void unavailability(UUID doctorId, LocalDate date,
                                LocalTime from, LocalTime to) {
        jdbc.sql("INSERT INTO t_doctor_unavailability (id, clinic_id, doctor_id, "
                        + "unavailable_date, from_time, to_time, kind, status) "
                        + "VALUES (:id, :c, :doc, :d, :from, :to, 'LEAVE', 'CONFIRMED')")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("doc", doctorId)
                .param("d", date)
                .param("from", from, java.sql.Types.TIME)
                .param("to", to, java.sql.Types.TIME)
                .update();
    }

    private void insertSlot(UUID doctorId, LocalDate date, String code,
                            String start, String end) {
        jdbc.sql("INSERT INTO t_slot_windows (id, clinic_id, doctor_id, slot_date, "
                        + "window_code, start_time, end_time, capacity) "
                        + "VALUES (:id, :c, :doc, :d, :code, :start, :end, 4)")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("doc", doctorId)
                .param("d", date).param("code", code)
                .param("start", LocalTime.parse(start))
                .param("end", LocalTime.parse(end))
                .update();
    }

    // ---------- helpers ----------

    private static TemplateCommand window(DayOfWeek day, String start, String end,
                                          Integer capacity) {
        return new TemplateCommand(null, day, null, LocalTime.parse(start),
                LocalTime.parse(end), capacity, null, null, null);
    }

    private SlotView slotOn(UUID doctorId, LocalDate date) {
        return service.listSlots(RECEPTION, doctorId, date, date).stream()
                .filter(slot -> slot.date().equals(date))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no slot for " + doctorId + " on " + date));
    }

    private void bookSeat(UUID windowId, UUID doctorId, String patientName) {
        UUID patientId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, full_name) "
                        + "VALUES (:id, :c, :phone, :name)")
                .param("id", patientId).param("c", CLINIC)
                .param("phone", "+9198" + Math.abs(patientId.hashCode() % 100_000_000))
                .param("name", patientName).update();
        jdbc.sql("INSERT INTO t_appointment_master "
                        + "(id, clinic_id, doctor_id, patient_id, slot_window_id, "
                        + "queue_position, status) VALUES (:id, :c, :d, :p, :w, 1, "
                        + "'BOOKED_EXPECTED')")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", doctorId)
                .param("p", patientId).param("w", windowId).update();
        jdbc.sql("UPDATE t_slot_windows SET booked_count = booked_count + 1 WHERE id = :id")
                .param("id", windowId).update();
    }

    private void clinic(UUID id, String name, int slotMins) {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, "
                        + "wa_display_phone, timezone, slot_duration_mins) "
                        + "VALUES (:id, :name, :pnid, '+919800000000', 'Asia/Kolkata', :mins)")
                .param("id", id).param("name", name)
                .param("pnid", "pn-" + id).param("mins", slotMins).update();
    }

    private void doctor(UUID id, UUID clinicId, String name, String specialization,
                        int consultMins) {
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name, specialization, "
                        + "consult_mins) VALUES (:id, :c, :name, :spec, :consult)")
                .param("id", id).param("c", clinicId).param("name", name)
                .param("spec", specialization).param("consult", consultMins).update();
    }

    private void createSchema() {
        jdbc.sql("""
                CREATE TABLE t_clinic_master (
                    id UUID PRIMARY KEY, name VARCHAR(150) NOT NULL,
                    wa_phone_number_id VARCHAR(64) NOT NULL, wa_display_phone VARCHAR(20) NOT NULL,
                    timezone VARCHAR(50) NOT NULL DEFAULT 'Asia/Kolkata',
                    slot_duration_mins INT NOT NULL DEFAULT 15,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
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
                CREATE TABLE t_patient_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, phone_e164 VARCHAR(20) NOT NULL,
                    full_name VARCHAR(150), opted_out BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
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
                    CONSTRAINT chk_doctor_schedule_time_range CHECK (start_time < end_time),
                    CONSTRAINT chk_doctor_schedule_capacity CHECK (capacity > 0))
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
                    notes TEXT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
    }
}
