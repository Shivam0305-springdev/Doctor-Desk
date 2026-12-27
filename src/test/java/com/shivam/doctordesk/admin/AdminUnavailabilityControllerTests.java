package com.shivam.doctordesk.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.shivam.doctordesk.booking.DoctorNotInClinicException;
import com.shivam.doctordesk.booking.UnavailabilityNotFoundException;
import com.shivam.doctordesk.booking.UnavailabilityService;
import com.shivam.doctordesk.booking.UnavailabilityService.Confirmation;
import com.shivam.doctordesk.booking.UnavailabilityService.Preview;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.Entry;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;

import tools.jackson.databind.ObjectMapper;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin API tests (issue #14) through MockMvc with the real API-key
 * interceptor, bean validation and ProblemDetail error handler wired, and the
 * service/clinic repositories mocked: auth, clinic/doctor scoping, request
 * validation, preview counts and idempotent confirmation responses.
 */
class AdminUnavailabilityControllerTests {

    private static final String API_KEY = "test-admin-key";
    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID DOCTOR_ID = UUID.randomUUID();
    private static final UUID UNAVAILABILITY_ID = UUID.randomUUID();
    private static final UUID WINDOW_ID = UUID.randomUUID();
    private static final UUID APPOINTMENT_ID = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(7);
    private static final String BASE = "/api/admin/clinics/" + CLINIC_ID + "/doctor-unavailability";

    private UnavailabilityService service;
    private ClinicRepository clinics;
    private DoctorUnavailabilityRepository records;
    private NotificationOutboxRepository outbox;
    private com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository audit;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(UnavailabilityService.class);
        clinics = mock(ClinicRepository.class);
        records = mock(DoctorUnavailabilityRepository.class);
        outbox = mock(NotificationOutboxRepository.class);
        audit = mock(com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.class);
        when(clinics.findActiveById(CLINIC_ID)).thenReturn(Optional.of(
                new Clinic(CLINIC_ID, "Clinic", "pn-1", "+919800000000", ZoneId.of("Asia/Kolkata"), 15)));
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminUnavailabilityController(service, clinics, records, outbox, audit))
                .setControllerAdvice(new AdminApiExceptionHandler())
                .setValidator(validator)
                .addInterceptors(new AdminApiKeyInterceptor(
                        new JsonSupport(new ObjectMapper()), API_KEY))
                .build();
    }

    private DoctorUnavailability record(Status status) {
        return new DoctorUnavailability(UNAVAILABILITY_ID, CLINIC_ID, DOCTOR_ID, DATE,
                null, null, Kind.LEAVE, "family function", status, "receptionist-1",
                Instant.parse("2026-12-26T10:00:00Z"), Instant.parse("2026-12-26T10:00:00Z"));
    }

    private Preview preview() {
        return new Preview(record(Status.DRAFT), List.of(WINDOW_ID), List.of(APPOINTMENT_ID), 1, 1);
    }

    private String createBody() {
        return """
                {"doctorId":"%s","unavailableDate":"%s","kind":"LEAVE","reasonInternal":"family function"}
                """.formatted(DOCTOR_ID, DATE);
    }

    @Test
    void createPreviewReturns201WithAffectedPatientCount() throws Exception {
        when(service.createPreview(eq(CLINIC_ID), eq(DOCTOR_ID), eq(DATE), isNull(), isNull(),
                eq(Kind.LEAVE), eq("family function"), eq("receptionist-1"))).thenReturn(preview());

        mvc.perform(post(BASE)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header(AdminUnavailabilityController.ACTOR_HEADER, "receptionist-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(UNAVAILABILITY_ID.toString()))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.fullDay").value(true))
                .andExpect(jsonPath("$.affectedPatientCount").value(1))
                .andExpect(jsonPath("$.affectedAppointmentIds[0]").value(APPOINTMENT_ID.toString()))
                .andExpect(jsonPath("$.affectedWindowCount").value(1));
    }

    @Test
    void createPreviewDefaultsActorAndAcceptsPartialRange() throws Exception {
        when(service.createPreview(any(), any(), any(), eq(LocalTime.of(10, 30)), eq(LocalTime.of(12, 0)),
                eq(Kind.BREAK), isNull(), eq("admin-api"))).thenReturn(preview());

        mvc.perform(post(BASE)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"doctorId":"%s","unavailableDate":"%s","fromTime":"10:30","toTime":"12:00","kind":"BREAK"}
                                """.formatted(DOCTOR_ID, DATE)))
                .andExpect(status().isCreated());
        verify(service).createPreview(any(), any(), any(), any(), any(), any(), any(), eq("admin-api"));
    }

    @Test
    void missingOrWrongApiKeyIs401ProblemJsonAndServiceIsNotCalled() throws Exception {
        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.title").value("Unauthorized"));
        mvc.perform(post(BASE)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, "wrong-key")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void unknownClinicIs404() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(clinics.findActiveById(unknown)).thenReturn(Optional.empty());

        mvc.perform(post("/api/admin/clinics/" + unknown + "/doctor-unavailability")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404));
        verifyNoInteractions(service);
    }

    @Test
    void doctorOutsideClinicIs404() throws Exception {
        when(service.createPreview(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new DoctorNotInClinicException("doctor is not an active doctor of clinic"));

        mvc.perform(post(BASE)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("doctor is not an active doctor of clinic"));
    }

    @Test
    void invalidRequestsAre400ProblemJson() throws Exception {
        // Partial range with only one bound, reversed range, missing fields, past date, malformed JSON.
        String[] bodies = {
                """
                {"doctorId":"%s","unavailableDate":"%s","fromTime":"10:30","kind":"BREAK"}""".formatted(DOCTOR_ID, DATE),
                """
                {"doctorId":"%s","unavailableDate":"%s","fromTime":"12:00","toTime":"10:30","kind":"BREAK"}""".formatted(DOCTOR_ID, DATE),
                """
                {"unavailableDate":"%s","kind":"BREAK"}""".formatted(DATE),
                """
                {"doctorId":"%s","unavailableDate":"%s","kind":"LEAVE"}""".formatted(
                        DOCTOR_ID, DATE.minusDays(30)),
                "{not json"};
        for (String body : bodies) {
            mvc.perform(post(BASE)
                            .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.status").value(400));
        }
        verifyNoInteractions(service);
    }

    @Test
    void previewEndpointRepreviewsDraft() throws Exception {
        when(service.applyPreview(CLINIC_ID, UNAVAILABILITY_ID, "admin-api")).thenReturn(preview());

        mvc.perform(post(BASE + "/" + UNAVAILABILITY_ID + "/preview")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.affectedPatientCount").value(1));
    }

    @Test
    void previewOfConfirmedRecordIs409AndUnknownIdIs404() throws Exception {
        when(service.applyPreview(CLINIC_ID, UNAVAILABILITY_ID, "admin-api"))
                .thenThrow(new IllegalStateException("only a DRAFT unavailability can be previewed"));
        mvc.perform(post(BASE + "/" + UNAVAILABILITY_ID + "/preview")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        UUID unknown = UUID.randomUUID();
        when(service.applyPreview(CLINIC_ID, unknown, "admin-api"))
                .thenThrow(new UnavailabilityNotFoundException("not found in clinic"));
        mvc.perform(post(BASE + "/" + unknown + "/preview")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void confirmReturnsClearResultAndRepeatIsIdempotent() throws Exception {
        when(service.confirm(CLINIC_ID, UNAVAILABILITY_ID, "admin-api"))
                .thenReturn(new Confirmation(record(Status.NOTIFIED), List.of(APPOINTMENT_ID), false, 1, 1))
                .thenReturn(new Confirmation(record(Status.NOTIFIED), List.of(APPOINTMENT_ID), true, 1, 0));

        mvc.perform(post(BASE + "/" + UNAVAILABILITY_ID + "/confirm")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmed").value(true))
                .andExpect(jsonPath("$.alreadyConfirmed").value(false))
                .andExpect(jsonPath("$.status").value("NOTIFIED"))
                .andExpect(jsonPath("$.enqueuedNotificationCount").value(1))
                .andExpect(jsonPath("$.newlyEnqueuedCount").value(1))
                .andExpect(jsonPath("$.affectedPatientCount").value(1));
        mvc.perform(post(BASE + "/" + UNAVAILABILITY_ID + "/confirm")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyConfirmed").value(true))
                .andExpect(jsonPath("$.newlyEnqueuedCount").value(0))
                .andExpect(jsonPath("$.affectedPatientCount").value(1));
    }

    @Test
    void confirmUnknownIdIs404AndClosedIs409() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(service.confirm(CLINIC_ID, unknown, "admin-api"))
                .thenThrow(new UnavailabilityNotFoundException("not found in clinic"));
        mvc.perform(post(BASE + "/" + unknown + "/confirm")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());

        when(service.confirm(CLINIC_ID, UNAVAILABILITY_ID, "admin-api"))
                .thenThrow(new IllegalStateException("is CLOSED and cannot be confirmed"));
        mvc.perform(post(BASE + "/" + UNAVAILABILITY_ID + "/confirm")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isConflict());
    }

    @Test
    void notificationsAreQueryableIncludingFailedForManualFollowUp() throws Exception {
        Entry failed = new Entry(UUID.randomUUID(), CLINIC_ID, UNAVAILABILITY_ID, APPOINTMENT_ID,
                NotificationOutboxRepository.Kind.INITIAL,
                "unavail:" + UNAVAILABILITY_ID + ":" + APPOINTMENT_ID, "+919800000001", "Dr A",
                DATE, LocalTime.of(10, 0), LocalTime.of(11, 0),
                NotificationOutboxRepository.Status.FAILED, 5,
                Instant.parse("2026-12-26T10:00:00Z"), null, null,
                "131026", "Undeliverable",
                Instant.parse("2026-12-26T10:00:00Z"), Instant.parse("2026-12-26T11:00:00Z"));
        when(records.findById(CLINIC_ID, UNAVAILABILITY_ID))
                .thenReturn(Optional.of(record(Status.NOTIFIED)));
        when(outbox.findByUnavailability(CLINIC_ID, UNAVAILABILITY_ID,
                NotificationOutboxRepository.Status.FAILED)).thenReturn(List.of(failed));

        mvc.perform(get(BASE + "/" + UNAVAILABILITY_ID + "/notifications")
                        .param("status", "FAILED")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].attempts").value(5))
                .andExpect(jsonPath("$[0].lastErrorCode").value("131026"))
                .andExpect(jsonPath("$[0].recipientPhone").value("+919800000001"))
                .andExpect(jsonPath("$[0].kind").value("INITIAL"))
                .andExpect(jsonPath("$[0].doctorName").value("Dr A"))
                .andExpect(jsonPath("$[0].appointmentDate").value(DATE.toString()))
                .andExpect(jsonPath("$[0].appointmentId").value(APPOINTMENT_ID.toString()));

        UUID unknown = UUID.randomUUID();
        when(records.findById(CLINIC_ID, unknown)).thenReturn(Optional.empty());
        mvc.perform(get(BASE + "/" + unknown + "/notifications")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }


    @Test
    void auditTrailShowsWhoConfirmedAndTotalsWithoutInternalReason() throws Exception {
        var summary = new com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.AuditSummary(
                "receptionist-1", Instant.parse("2026-12-26T10:00:00Z"),
                "manager-1", Instant.parse("2026-12-26T10:05:00Z"),
                2, 1, 1, 0, 1, 1, 0, 1);
        var event = new com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.AuditEvent(
                UUID.randomUUID(), CLINIC_ID, UNAVAILABILITY_ID,
                com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.EventType.CONFIRMED,
                "manager-1", null, 2, Instant.parse("2026-12-26T10:05:00Z"));
        when(audit.summary(CLINIC_ID, UNAVAILABILITY_ID)).thenReturn(Optional.of(summary));
        when(audit.findByUnavailability(CLINIC_ID, UNAVAILABILITY_ID)).thenReturn(List.of(event));

        mvc.perform(get(BASE + "/" + UNAVAILABILITY_ID + "/audit")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.createdBy").value("receptionist-1"))
                .andExpect(jsonPath("$.confirmedBy").value("manager-1"))
                .andExpect(jsonPath("$.noticesQueued").value(2))
                .andExpect(jsonPath("$.noticesFailed").value(1))
                .andExpect(jsonPath("$.patientsRescheduled").value(1))
                .andExpect(jsonPath("$.patientsAwaitingResponse").value(1))
                .andExpect(jsonPath("$.events[0].eventType").value("CONFIRMED"))
                .andExpect(jsonPath("$.reasonInternal").doesNotExist());

        UUID unknown = UUID.randomUUID();
        when(audit.summary(CLINIC_ID, unknown)).thenReturn(Optional.empty());
        mvc.perform(get(BASE + "/" + unknown + "/audit")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
        mvc.perform(get(BASE + "/" + UNAVAILABILITY_ID + "/audit"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void malformedClinicIdIs400() throws Exception {
        mvc.perform(post("/api/admin/clinics/not-a-uuid/doctor-unavailability")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
