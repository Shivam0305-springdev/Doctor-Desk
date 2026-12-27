package com.shivam.doctordesk.portal;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicView;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorView;
import com.shivam.doctordesk.portal.PortalScheduleService.GenerationView;
import com.shivam.doctordesk.portal.PortalScheduleService.ImpactView;
import com.shivam.doctordesk.portal.PortalScheduleService.ScheduleCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.ScheduleView;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotChangeView;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotView;
import com.shivam.doctordesk.portal.PortalScheduleService.TemplateView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Portal doctor/schedule/slot HTTP layer (issue #35): endpoint shapes
 * for the frontend (consultMins, HH:mm slot start/end with
 * capacity/bookedCount, slotDurationMins), the {@code specialisation}
 * and {@code start}/{@code end} aliases, clinic taken from the JWT
 * principal (never the body), and problem+json for 400/403/404/409.
 */
class PortalScheduleControllerTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID SLOT = UUID.randomUUID();
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 28);

    private PortalScheduleService service;
    private PortalDirectoryService directory;
    private MockMvc mvc;

    private DoctorView doctor() {
        return new DoctorView(DOCTOR, CLINIC, "Dr A", "General", "General", 15, true,
                Instant.now(), Instant.now(), List.of());
    }

    private ScheduleView schedule() {
        return new ScheduleView(DOCTOR, 15, List.of(new TemplateView(UUID.randomUUID(),
                DOCTOR, DayOfWeek.MONDAY, "MON_1000_1100", LocalTime.of(10, 0),
                LocalTime.of(11, 0), LocalTime.of(10, 0), LocalTime.of(11, 0),
                4, 4, MONDAY, null, true)), null, null, List.of());
    }

    private SlotView slot() {
        return new SlotView(SLOT, CLINIC, DOCTOR, "Dr A", MONDAY, "MON_1000_1100",
                LocalTime.of(10, 0), LocalTime.of(11, 0), LocalTime.of(10, 0),
                LocalTime.of(11, 0), 4, 2, 2, 15, "AVAILABLE", true, true, false, true,
                false, UUID.randomUUID());
    }

    private void authenticate(ClinicRole role) {
        ClinicPrincipal principal = new ClinicPrincipal(UUID.randomUUID(), CLINIC, role,
                role == ClinicRole.DOCTOR ? DOCTOR : null, "Staff", null);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority(role.authority()))));
    }

    @BeforeEach
    void setUp() {
        service = mock(PortalScheduleService.class);
        directory = mock(PortalDirectoryService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new PortalDoctorController(service),
                        new PortalSlotController(service),
                        new PortalClinicController(directory))
                .setControllerAdvice(new PortalApiExceptionHandler())
                .setValidator(validator)
                .build();
        authenticate(ClinicRole.RECEPTION);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void listDoctorsIncludesConsultMins() throws Exception {
        when(service.listDoctors(any(), eq(false))).thenReturn(List.of(doctor()));

        mvc.perform(get("/api/doctors"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Dr A"))
                .andExpect(jsonPath("$[0].consultMins").value(15))
                .andExpect(jsonPath("$[0].specialisation").value("General"))
                .andExpect(jsonPath("$[0].active").value(true));
    }

    @Test
    void createDoctorAcceptsSpecialisationAliasAndIgnoresClinicId() throws Exception {
        when(service.createDoctor(any(), any())).thenReturn(doctor());

        mvc.perform(post("/api/doctors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Dr A", "specialisation": "General",
                                 "consultMins": 15, "clinicId": "%s"}
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(DOCTOR.toString()));

        ArgumentCaptor<PortalScheduleService.DoctorCommand> command =
                ArgumentCaptor.forClass(PortalScheduleService.DoctorCommand.class);
        verify(service).createDoctor(any(), command.capture());
        assertThat(command.getValue().specialization()).isEqualTo("General");
        assertThat(command.getValue().consultMins()).isEqualTo(15);
    }

    @Test
    void putScheduleAcceptsConsultMinsAndStartEndAliases() throws Exception {
        when(service.replaceSchedule(any(), eq(DOCTOR), any())).thenReturn(schedule());

        mvc.perform(put("/api/doctors/" + DOCTOR + "/schedule")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"consultMins": 15, "templates": [
                                  {"dayOfWeek": "MONDAY", "start": "10:00", "end": "11:00"},
                                  {"dayOfWeek": "MONDAY", "startTime": "17:00",
                                   "endTime": "19:00", "capacity": 6}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.consultMins").value(15))
                .andExpect(jsonPath("$.templates[0].start").value("10:00"))
                .andExpect(jsonPath("$.templates[0].end").value("11:00"))
                .andExpect(jsonPath("$.templates[0].capacity").value(4));

        ArgumentCaptor<ScheduleCommand> command =
                ArgumentCaptor.forClass(ScheduleCommand.class);
        verify(service).replaceSchedule(any(), eq(DOCTOR), command.capture());
        assertThat(command.getValue().consultMins()).isEqualTo(15);
        assertThat(command.getValue().templates()).hasSize(2);
        assertThat(command.getValue().templates().get(0).startTime())
                .isEqualTo(LocalTime.of(10, 0));
        assertThat(command.getValue().templates().get(0).capacity()).isNull();
        assertThat(command.getValue().templates().get(1).capacity()).isEqualTo(6);
    }

    @Test
    void previewRouteReturnsImpactWithoutSaving() throws Exception {
        when(service.previewSchedule(any(), eq(DOCTOR), any())).thenReturn(new ImpactView(
                MONDAY, MONDAY.plusDays(14), 3, 0, 1, 1, 0, 0, 0, 2,
                List.of(), List.of(), List.of("1 booked window(s) keep their times")));

        mvc.perform(post("/api/doctors/" + DOCTOR + "/schedule/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templates": []}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keptBooked").value(1))
                .andExpect(jsonPath("$.cancelled").value(1))
                .andExpect(jsonPath("$.affectedBookings").isArray());
    }

    @Test
    void listSlotsIncludesHhMmStartEndCapacityBookedCount() throws Exception {
        when(service.listSlots(any(), eq(DOCTOR), eq(MONDAY), eq(MONDAY.plusDays(7))))
                .thenReturn(List.of(slot()));

        mvc.perform(get("/api/slots")
                        .param("doctorId", DOCTOR.toString())
                        .param("from", "2026-12-28")
                        .param("to", "2027-01-04"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].start").value("10:00"))
                .andExpect(jsonPath("$[0].end").value("11:00"))
                .andExpect(jsonPath("$[0].startTime").value("10:00"))
                .andExpect(jsonPath("$[0].capacity").value(4))
                .andExpect(jsonPath("$[0].bookedCount").value(2))
                .andExpect(jsonPath("$[0].seatsLeft").value(2));
    }

    @Test
    void patchSlotAndGenerateShapes() throws Exception {
        when(service.patchSlot(any(), eq(SLOT), any()))
                .thenReturn(new SlotChangeView(slot(), List.of("full"), List.of()));
        mvc.perform(patch("/api/slots/" + SLOT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"capacity": 2}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slot.capacity").value(4))
                .andExpect(jsonPath("$.warnings[0]").value("full"));

        when(service.generate(any(), isNull(), isNull())).thenReturn(new GenerationView(
                CLINIC, null, 14, 1, 2, 6, 0, 0, 0, 0, 6, 0, 12));
        mvc.perform(post("/api/slots/generate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(6))
                .andExpect(jsonPath("$.horizonDays").value(14));
    }

    @Test
    void clinicSettingsIncludeSlotDurationMins() throws Exception {
        when(directory.getClinic(any()))
                .thenReturn(new ClinicView(CLINIC, "City Clinic", "Asia/Kolkata",
                        "+919800000000", 20));
        mvc.perform(get("/api/clinic"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slotDurationMins").value(20));

        when(directory.patchClinic(any(), any()))
                .thenReturn(new ClinicView(CLINIC, "City Clinic", "Asia/Kolkata",
                        "+919800000000", 10));
        mvc.perform(patch("/api/clinic")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"slotDurationMins": 10}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slotDurationMins").value(10));
    }

    @Test
    void errorsAreProblemJson() throws Exception {
        when(service.getDoctor(any(), eq(DOCTOR)))
                .thenThrow(PortalException.notFound("Doctor not found in this clinic."));
        mvc.perform(get("/api/doctors/" + DOCTOR))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.detail").value("Doctor not found in this clinic."));

        when(service.deleteDoctor(any(), eq(DOCTOR)))
                .thenThrow(AuthException.forbidden("Role DOCTOR cannot perform this action."));
        mvc.perform(delete("/api/doctors/" + DOCTOR))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        when(service.patchSlot(any(), eq(SLOT), any()))
                .thenThrow(PortalException.conflict("Capacity 1 is below the booked count 2."));
        mvc.perform(patch("/api/slots/" + SLOT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"capacity": 1}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        mvc.perform(post("/api/doctors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "", "consultMins": 0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }
}
