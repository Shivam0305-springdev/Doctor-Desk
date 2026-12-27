package com.shivam.doctordesk.portal;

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
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.AppointmentView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.AuditView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.Command;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.ImpactView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.NonResponderView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.RevocationView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.UnavailabilityView;
import com.shivam.doctordesk.portal.PortalUnavailabilityService.WindowView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Portal unavailability HTTP layer (issue #36): endpoint shapes for
 * the frontend (impact windows/booked patients, HH:mm times, date and
 * reason aliases, clinic from the JWT principal never the body) and
 * problem+json for 400/403/404/409.
 */
class PortalUnavailabilityControllerTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID UNAVAILABILITY = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 29);

    private PortalUnavailabilityService service;
    private MockMvc mvc;

    private WindowView window() {
        return new WindowView(UUID.randomUUID(), DATE, "MORNING", LocalTime.of(9, 0),
                LocalTime.of(10, 0), LocalTime.of(9, 0), LocalTime.of(10, 0),
                4, 2, "BLOCKED", false, false);
    }

    private AppointmentView appointment() {
        return new AppointmentView(UUID.randomUUID(), UUID.randomUUID(), DATE, "MORNING",
                LocalTime.of(9, 0), LocalTime.of(10, 0), UUID.randomUUID(),
                "Patient One", "+919800000001", "RESCHEDULE_REQUIRED", 1);
    }

    private UnavailabilityView view(Status status) {
        return new UnavailabilityView(UNAVAILABILITY, CLINIC, DOCTOR, DATE, DATE,
                null, null, true, Kind.LEAVE, status, "family function", "family function",
                "Ritu Reception", Instant.now(), Instant.now(),
                1, List.of(window()), 1, 1, List.of(appointment()),
                1, 1, status == Status.NOTIFIED, false,
                status == Status.NOTIFIED ? 1L : null,
                status == Status.NOTIFIED ? 1 : null, List.of());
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
        service = mock(PortalUnavailabilityService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new PortalUnavailabilityController(service))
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
    void previewReturnsImpactAndAcceptsAliases() throws Exception {
        when(service.previewImpact(any(), eq(DOCTOR), any())).thenReturn(new ImpactView(
                DOCTOR, DATE, DATE, LocalTime.of(10, 30), LocalTime.of(12, 0), false,
                Kind.BREAK, 1, List.of(window()), 1, 1, List.of(appointment()), List.of()));

        mvc.perform(post("/api/doctors/{id}/unavailability/preview", DOCTOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"unavailableDate":"2026-12-29","start":"10:30","end":"12:00",
                                 "reasonInternal":"dentist","clinic_id":"ignored"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.affectedWindowCount").value(1))
                .andExpect(jsonPath("$.affectedPatientCount").value(1))
                .andExpect(jsonPath("$.affectedWindows[0].startTime").value("09:00"))
                .andExpect(jsonPath("$.affectedAppointments[0].patientName")
                        .value("Patient One"));

        ArgumentCaptor<Command> command = ArgumentCaptor.forClass(Command.class);
        org.mockito.Mockito.verify(service).previewImpact(any(), eq(DOCTOR), command.capture());
        assertThat(command.getValue().date()).isEqualTo(DATE);
        assertThat(command.getValue().fromTime()).isEqualTo(LocalTime.of(10, 30));
        assertThat(command.getValue().reason()).isEqualTo("dentist");
    }

    @Test
    void createConfirmListGetShapes() throws Exception {
        when(service.create(any(), eq(DOCTOR), any())).thenReturn(view(Status.DRAFT));
        when(service.confirm(any(), eq(DOCTOR), eq(UNAVAILABILITY)))
                .thenReturn(view(Status.NOTIFIED));
        when(service.list(any(), eq(DOCTOR), eq(DATE), isNull(), eq(Status.DRAFT)))
                .thenReturn(List.of(view(Status.DRAFT)));
        when(service.get(any(), eq(DOCTOR), eq(UNAVAILABILITY))).thenReturn(view(Status.DRAFT));
        when(service.preview(any(), eq(DOCTOR), eq(UNAVAILABILITY)))
                .thenReturn(view(Status.DRAFT));

        mvc.perform(post("/api/doctors/{id}/unavailability", DOCTOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"date":"2026-12-29","fullDay":true,
                                 "reason":"family function","confirm":false}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.fullDay").value(true))
                .andExpect(jsonPath("$.reason").value("family function"))
                .andExpect(jsonPath("$.affectedPatientCount").value(1));

        mvc.perform(post("/api/doctors/{id}/unavailability/{uid}/confirm",
                        DOCTOR, UNAVAILABILITY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOTIFIED"))
                .andExpect(jsonPath("$.enqueuedNotificationCount").value(1));

        mvc.perform(post("/api/doctors/{id}/unavailability/{uid}/preview",
                        DOCTOR, UNAVAILABILITY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));

        mvc.perform(get("/api/doctors/{id}/unavailability", DOCTOR)
                        .param("from", "2026-12-29").param("status", "DRAFT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(UNAVAILABILITY.toString()));

        mvc.perform(get("/api/doctors/{id}/unavailability/{uid}", DOCTOR, UNAVAILABILITY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doctorId").value(DOCTOR.toString()));
    }

    @Test
    void deleteAuditAndNonResponderShapes() throws Exception {
        when(service.revoke(any(), eq(DOCTOR), eq(UNAVAILABILITY))).thenReturn(
                new RevocationView(view(Status.CLOSED), true, false, 2, 1, false,
                        null, List.of("restored")));
        when(service.audit(any(), eq(DOCTOR), eq(UNAVAILABILITY))).thenReturn(new AuditView(
                UNAVAILABILITY, DOCTOR, "family function", "Ritu Reception", Instant.now(),
                "Ritu Reception", Instant.now(), 1, 1, 1, 0, 0, 0, 0, 0, 1, List.of()));
        when(service.nonResponders(any(), eq(DOCTOR), eq(UNAVAILABILITY),
                eq(FollowUpReason.NON_RESPONDER), eq(10))).thenReturn(List.of(
                new NonResponderView(FollowUpReason.NON_RESPONDER, UNAVAILABILITY,
                        UUID.randomUUID(), "RESCHEDULE_REQUIRED", 1, UUID.randomUUID(),
                        "Patient One", "+919800000001", DOCTOR, "Dr A", DATE,
                        LocalTime.of(9, 0), LocalTime.of(10, 0),
                        NotificationOutboxRepository.Status.SENT, Instant.now(), null, null)));

        mvc.perform(delete("/api/doctors/{id}/unavailability/{uid}", DOCTOR, UNAVAILABILITY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revoked").value(true))
                .andExpect(jsonPath("$.restoredWindowCount").value(2))
                .andExpect(jsonPath("$.unavailability.status").value("CLOSED"));

        mvc.perform(get("/api/doctors/{id}/unavailability/{uid}/audit",
                        DOCTOR, UNAVAILABILITY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reason").value("family function"))
                .andExpect(jsonPath("$.patientsNotified").value(1))
                .andExpect(jsonPath("$.createdBy").value("Ritu Reception"));

        mvc.perform(get("/api/doctors/{id}/unavailability/{uid}/non-responders",
                        DOCTOR, UNAVAILABILITY)
                        .param("reason", "NON_RESPONDER").param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].reason").value("NON_RESPONDER"))
                .andExpect(jsonPath("$[0].patientName").value("Patient One"));
    }

    @Test
    void errorsAreProblemJson() throws Exception {
        when(service.create(any(), eq(DOCTOR), any()))
                .thenThrow(PortalException.badRequest("date is in the past."));
        when(service.get(any(), eq(DOCTOR), eq(UNAVAILABILITY)))
                .thenThrow(PortalException.notFound("Unavailability not found in this clinic."));
        when(service.confirm(any(), eq(DOCTOR), eq(UNAVAILABILITY)))
                .thenThrow(PortalException.conflict("already closed"));
        when(service.revoke(any(), eq(DOCTOR), eq(UNAVAILABILITY)))
                .thenThrow(AuthException.forbidden("Doctors can only manage their own schedule."));

        mvc.perform(post("/api/doctors/{id}/unavailability", DOCTOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"2026-12-01\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("date is in the past."));
        mvc.perform(get("/api/doctors/{id}/unavailability/{uid}", DOCTOR, UNAVAILABILITY))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(post("/api/doctors/{id}/unavailability/{uid}/confirm",
                        DOCTOR, UNAVAILABILITY))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/doctors/{id}/unavailability/{uid}", DOCTOR, UNAVAILABILITY))
                .andExpect(status().isForbidden());
        // Malformed body / oversized reason: 400 problem+json.
        mvc.perform(post("/api/doctors/{id}/unavailability", DOCTOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"not-a-date\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/doctors/{id}/unavailability", DOCTOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"2026-12-29\",\"reason\":\"" + "x".repeat(1001)
                                + "\"}"))
                .andExpect(status().isBadRequest());
    }
}
