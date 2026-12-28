package com.shivam.doctordesk.portal;

import java.time.Instant;
import java.time.LocalDate;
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

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.portal.PortalDirectoryService.ClinicContextView;
import com.shivam.doctordesk.portal.PortalDirectoryService.ClinicProfilePatch;
import com.shivam.doctordesk.portal.PortalDirectoryService.CsvExport;
import com.shivam.doctordesk.portal.PortalDirectoryService.FaqEntry;
import com.shivam.doctordesk.portal.PortalDirectoryService.MergeView;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientDetail;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientPage;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientPatch;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientSummary;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Portal patient directory / clinic profile / export HTTP layer
 * (issue #38): endpoint shapes, clinic from the JWT principal (never the
 * body), profile ETag + If-None-Match 304 for the AI context, CSV
 * attachment headers, and problem+json errors.
 */
class PortalPatientControllerTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID PATIENT = UUID.randomUUID();
    private static final UUID DUPLICATE = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-28T04:30:00Z");

    private PortalDirectoryService directory;
    private MockMvc mvc;

    private PatientSummary summary() {
        return new PatientSummary(PATIENT, "Asha Rao", "+919883146865", "PATIENT_CONFIRMED",
                true, T0, "STOP", 3, LocalDate.of(2026, 12, 20), T0, T0);
    }

    private PatientDetail detail() {
        return new PatientDetail(PATIENT, "Asha Rao", "+919883146865", "PATIENT_CONFIRMED",
                "Morning slots", true, T0, "STOP", 3, 1, LocalDate.of(2026, 12, 20),
                List.of(), T0, T0);
    }

    private ClinicView clinicView(long version) {
        return new ClinicView(CLINIC, "City Care", "Asia/Kolkata", "+918000000000", 15,
                "City Care", "12 MG Road", "Pune", "+919883146865", "care@citycare.example",
                50000L, List.of("General consult"),
                List.of(new FaqEntry("Fee?", "Rs 500.")), version, T0);
    }

    private void authenticate(ClinicRole role) {
        ClinicPrincipal principal = new ClinicPrincipal(UUID.randomUUID(), CLINIC, role,
                role == ClinicRole.DOCTOR ? UUID.randomUUID() : null, "Staff", null);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority(role.authority()))));
    }

    @BeforeEach
    void setUp() {
        directory = mock(PortalDirectoryService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new PortalPatientController(directory),
                        new PortalClinicController(directory),
                        new PortalExportController(directory))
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
    void listSearchesPatientsPaginated() throws Exception {
        when(directory.listPatients(any(), eq("asha"), eq(true), eq(0), eq(20)))
                .thenReturn(new PatientPage(List.of(summary()), 0, 20, 1, 1));
        mvc.perform(get("/api/patients").param("search", "asha").param("optedOut", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].name").value("Asha Rao"))
                .andExpect(jsonPath("$.content[0].nameSource").value("PATIENT_CONFIRMED"))
                .andExpect(jsonPath("$.content[0].optedOut").value(true))
                .andExpect(jsonPath("$.content[0].optOutSource").value("STOP"))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void detailPatchAndMergeShapes() throws Exception {
        when(directory.getPatient(any(), eq(PATIENT), eq(50))).thenReturn(detail());
        mvc.perform(get("/api/patients/" + PATIENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notes").value("Morning slots"))
                .andExpect(jsonPath("$.upcomingCount").value(1));

        when(directory.patchPatient(any(), eq(PATIENT), any())).thenReturn(detail());
        mvc.perform(patch("/api/patients/" + PATIENT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Asha Rao", "optedOut": false}
                                """))
                .andExpect(status().isOk());
        ArgumentCaptor<PatientPatch> patchCaptor = ArgumentCaptor.forClass(PatientPatch.class);
        verify(directory).patchPatient(any(), eq(PATIENT), patchCaptor.capture());
        assertThat(patchCaptor.getValue().name()).isEqualTo("Asha Rao");
        assertThat(patchCaptor.getValue().optedOut()).isFalse();

        when(directory.mergePatient(any(), eq(PATIENT), eq(DUPLICATE)))
                .thenReturn(new MergeView(summary(), DUPLICATE, 2, 1));
        mvc.perform(post("/api/patients/" + PATIENT + "/merge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duplicatePatientId\": \"" + DUPLICATE + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mergedPatientId").value(DUPLICATE.toString()))
                .andExpect(jsonPath("$.appointmentsMoved").value(2));

        mvc.perform(post("/api/patients/" + PATIENT + "/merge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void clinicProfileEtagAndContextConditionalGet() throws Exception {
        when(directory.getClinic(any())).thenReturn(clinicView(3));
        mvc.perform(get("/api/clinic"))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"clinic-profile-v3\""))
                .andExpect(jsonPath("$.profileVersion").value(3))
                .andExpect(jsonPath("$.consultationFeePaise").value(50000))
                .andExpect(jsonPath("$.faq[0].question").value("Fee?"))
                .andExpect(jsonPath("$.services[0]").value("General consult"));
        mvc.perform(get("/api/clinic").header("If-None-Match", "\"clinic-profile-v3\""))
                .andExpect(status().isNotModified())
                .andExpect(header().string("ETag", "\"clinic-profile-v3\""));
        mvc.perform(get("/api/clinic").header("If-None-Match", "\"clinic-profile-v2\""))
                .andExpect(status().isOk());

        when(directory.getClinicContext(any())).thenReturn(new ClinicContextView(
                CLINIC, "City Care", "City Care", "12 MG Road", "Pune", "Asia/Kolkata",
                "+919883146865", "care@citycare.example", "+918000000000", 50000L,
                List.of("General consult"), List.of(new FaqEntry("Fee?", "Rs 500.")), 3, T0));
        mvc.perform(get("/api/clinic/context")
                        .header("If-None-Match", "W/\"clinic-profile-v3\""))
                .andExpect(status().isNotModified());
        mvc.perform(get("/api/clinic/context"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profileVersion").value(3))
                .andExpect(jsonPath("$.city").value("Pune"));

        authenticate(ClinicRole.ADMIN);
        when(directory.patchClinic(any(), any())).thenReturn(clinicView(4));
        mvc.perform(patch("/api/clinic")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"address": "12 MG Road", "consultationFeePaise": 50000,
                                 "services": ["General consult"],
                                 "faq": [{"question": "Fee?", "answer": "Rs 500."}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"clinic-profile-v4\""))
                .andExpect(jsonPath("$.profileVersion").value(4));
        ArgumentCaptor<ClinicProfilePatch> captor =
                ArgumentCaptor.forClass(ClinicProfilePatch.class);
        verify(directory).patchClinic(any(), captor.capture());
        assertThat(captor.getValue().faq())
                .containsExactly(new FaqEntry("Fee?", "Rs 500."));
        assertThat(captor.getValue().consultationFeePaise()).isEqualTo(50000L);
    }

    @Test
    void exportsStreamCsvAttachments() throws Exception {
        authenticate(ClinicRole.ADMIN);
        when(directory.exportPatients(any(), isNull(), isNull()))
                .thenReturn(new CsvExport("patients-2026-12-28.csv",
                        "patient_id,name\r\n1,Asha\r\n", 1, false));
        mvc.perform(get("/api/exports/patients.csv"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/csv"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"patients-2026-12-28.csv\""))
                .andExpect(header().string("X-Export-Rows", "1"))
                .andExpect(header().string("X-Export-Truncated", "false"))
                .andExpect(content().string("patient_id,name\r\n1,Asha\r\n"));

        when(directory.exportAppointments(any(), eq(LocalDate.of(2026, 12, 1)),
                eq(LocalDate.of(2026, 12, 31))))
                .thenReturn(new CsvExport("appointments.csv", "id\r\n", 0, false));
        mvc.perform(get("/api/exports/appointments.csv")
                        .param("from", "2026-12-01").param("to", "2026-12-31"))
                .andExpect(status().isOk());
    }

    @Test
    void errorsAreProblemJson() throws Exception {
        when(directory.getPatient(any(), eq(PATIENT), eq(50)))
                .thenThrow(PortalException.notFound("Patient not found in this clinic."));
        mvc.perform(get("/api/patients/" + PATIENT))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.detail").value("Patient not found in this clinic."));
    }
}
