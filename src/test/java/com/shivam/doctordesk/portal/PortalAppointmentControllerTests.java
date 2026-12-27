package com.shivam.doctordesk.portal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.portal.PortalAppointmentService.AppointmentDetail;
import com.shivam.doctordesk.portal.PortalAppointmentService.AppointmentSummary;
import com.shivam.doctordesk.portal.PortalAppointmentService.DayView;
import com.shivam.doctordesk.portal.PortalAppointmentService.DoctorDay;
import com.shivam.doctordesk.portal.PortalAppointmentService.DoctorView;
import com.shivam.doctordesk.portal.PortalAppointmentService.PageView;
import com.shivam.doctordesk.portal.PortalAppointmentService.PatientView;
import com.shivam.doctordesk.portal.PortalAppointmentService.RescheduleResponse;
import com.shivam.doctordesk.portal.PortalAppointmentService.WindowDay;
import com.shivam.doctordesk.portal.PortalAppointmentService.WindowView;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Portal appointment HTTP layer (issue #34): endpoint shapes for the
 * frontend, clinic taken from the JWT principal (never the body),
 * problem+json errors for 400/403/404/409, and the literal
 * {@code /day-view} route winning over {@code /{appointmentId}}.
 */
class PortalAppointmentControllerTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID WINDOW = UUID.randomUUID();
    private static final UUID APPOINTMENT = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);

    private PortalAppointmentService service;
    private MockMvc mvc;

    private AppointmentSummary summary() {
        return new AppointmentSummary(APPOINTMENT, CLINIC, AppointmentStatus.BOOKED_EXPECTED,
                AppointmentSource.WALK_IN, 2, "Expected ~10:15 AM (subject to queue)", null,
                new PatientView(UUID.randomUUID(), "Rahul Sharma", "+919876543210"),
                new DoctorView(DOCTOR, "Dr A", "General"),
                new WindowView(WINDOW, "MORNING", DATE, LocalTime.of(10, 0),
                        LocalTime.of(11, 0), 4, 2, 2),
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                Instant.now(), Instant.now());
    }

    private AppointmentDetail detail() {
        AppointmentSummary s = summary();
        return new AppointmentDetail(s.id(), s.clinicId(), s.status(), s.source(),
                s.queuePosition(), s.expectedTimeNote(), s.notes(), s.patient(), s.doctor(),
                s.window(), s.windowStart(), s.windowEnd(), s.windowCapacity(),
                s.createdAt(), s.updatedAt(), List.of());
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
        service = mock(PortalAppointmentService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new PortalAppointmentController(service))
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
    void listPassesFiltersAndReturnsPageShape() throws Exception {
        when(service.list(any(), eq(DATE), eq(DOCTOR), eq(AppointmentStatus.CONFIRMED),
                eq("rahul"), eq(0), eq(20)))
                .thenReturn(new PageView(List.of(summary()), 0, 20, 1, 1));

        mvc.perform(get("/api/appointments")
                        .param("date", "2026-12-28")
                        .param("doctorId", DOCTOR.toString())
                        .param("status", "CONFIRMED")
                        .param("search", "rahul"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].source").value("WALK_IN"))
                .andExpect(jsonPath("$.content[0].queuePosition").value(2))
                .andExpect(jsonPath("$.content[0].patient.name").value("Rahul Sharma"))
                .andExpect(jsonPath("$.content[0].doctor.name").value("Dr A"))
                .andExpect(jsonPath("$.content[0].window.seatsLeft").value(2))
                // Flat slots-model fields the portal UI reads (issue #35).
                .andExpect(jsonPath("$.content[0].windowStart").value("10:00:00"))
                .andExpect(jsonPath("$.content[0].windowEnd").value("11:00:00"))
                .andExpect(jsonPath("$.content[0].windowCapacity").value(4))
                .andExpect(jsonPath("$.content[0].expectedTimeNote")
                        .value("Expected ~10:15 AM (subject to queue)"));
    }

    @Test
    void dayViewRouteIsNotCapturedByAppointmentId() throws Exception {
        when(service.dayView(any(), eq(DATE), isNull())).thenReturn(new DayView(DATE,
                List.of(new DoctorDay(new DoctorView(DOCTOR, "Dr A", "General"),
                        List.of(new WindowDay(WINDOW, "MORNING", DATE, LocalTime.of(10, 0),
                                LocalTime.of(11, 0), 4, 2, 2, "AVAILABLE", true,
                                List.of(summary())))))));

        mvc.perform(get("/api/appointments/day-view").param("date", "2026-12-28"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value("2026-12-28"))
                .andExpect(jsonPath("$.doctors[0].windows[0].bookedCount").value(2))
                .andExpect(jsonPath("$.doctors[0].windows[0].capacity").value(4))
                .andExpect(jsonPath("$.doctors[0].windows[0].queue[0].patient.name")
                        .value("Rahul Sharma"));
    }

    @Test
    void getDetailAndCrossClinic404() throws Exception {
        when(service.get(any(), eq(APPOINTMENT))).thenReturn(detail());
        mvc.perform(get("/api/appointments/" + APPOINTMENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(APPOINTMENT.toString()))
                .andExpect(jsonPath("$.auditTrail").isArray());

        UUID foreign = UUID.randomUUID();
        when(service.get(any(), eq(foreign)))
                .thenThrow(PortalException.notFound("Appointment not found in this clinic."));
        mvc.perform(get("/api/appointments/" + foreign))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
        mvc.perform(get("/api/appointments/not-a-uuid"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createWalkInReturns201AndIgnoresBodyClinicId() throws Exception {
        when(service.createWalkIn(any(), any())).thenReturn(detail());

        mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientName":"Rahul Sharma","patientPhone":"9876543210",
                                 "doctorId":"%s","windowId":"%s",
                                 "clinicId":"%s","clinic_id":"%s"}
                                """.formatted(DOCTOR, WINDOW, UUID.randomUUID(),
                                UUID.randomUUID())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.source").value("WALK_IN"));
        // The command carries no clinic: tenant comes from the principal.
        verify(service).createWalkIn(any(), any());
    }

    @Test
    void createValidationAndFullWindowConflict() throws Exception {
        mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
        mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
                        .content("not-json"))
                .andExpect(status().isBadRequest());

        when(service.createWalkIn(any(), any()))
                .thenThrow(PortalException.conflict("This window is full or no longer available."));
        mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientName":"Rahul Sharma","patientPhone":"9876543210",
                                 "doctorId":"%s","windowId":"%s"}
                                """.formatted(DOCTOR, WINDOW)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
    }

    @Test
    void patchStatusAndInvalidTransitionConflict() throws Exception {
        when(service.changeStatus(any(), eq(APPOINTMENT), eq(AppointmentStatus.CONFIRMED)))
                .thenReturn(detail());
        mvc.perform(patch("/api/appointments/" + APPOINTMENT + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"CONFIRMED"}
                                """))
                .andExpect(status().isOk());

        when(service.changeStatus(any(), eq(APPOINTMENT), eq(AppointmentStatus.CANCELLED)))
                .thenThrow(PortalException.conflict(
                        "Cannot move appointment from CANCELLED to CANCELLED."));
        mvc.perform(patch("/api/appointments/" + APPOINTMENT + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"CANCELLED"}
                                """))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/appointments/" + APPOINTMENT + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"NOT_A_STATUS"}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rescheduleReturnsReplacementAndNotificationOutcome() throws Exception {
        when(service.reschedule(any(), eq(APPOINTMENT), eq(WINDOW), isNull()))
                .thenReturn(new RescheduleResponse(detail(), APPOINTMENT, "SENT"));

        mvc.perform(post("/api/appointments/" + APPOINTMENT + "/reschedule")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"windowId":"%s"}
                                """.formatted(WINDOW)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previousAppointmentId").value(APPOINTMENT.toString()))
                .andExpect(jsonPath("$.whatsappNotification").value("SENT"))
                .andExpect(jsonPath("$.appointment.id").value(APPOINTMENT.toString()));
    }

    @Test
    void roleDenialIs403AndMissingLoginIs401() throws Exception {
        authenticate(ClinicRole.DOCTOR);
        when(service.list(any(), any(), any(), any(), any(), eq(0), eq(20)))
                .thenThrow(AuthException.forbidden(
                        "Doctors can only manage their own schedule."));
        mvc.perform(get("/api/appointments"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        SecurityContextHolder.clearContext();
        mvc.perform(get("/api/appointments")).andExpect(status().isUnauthorized());
    }
}
