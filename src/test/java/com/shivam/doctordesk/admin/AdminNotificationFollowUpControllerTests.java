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

import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUp;
import com.shivam.doctordesk.infrastructure.persistence.NotificationOutboxRepository.FollowUpReason;
import com.shivam.doctordesk.notification.NotificationReminderService;

import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Receptionist follow-up API tests (issue #18) through MockMvc with the
 * real API-key interceptor and ProblemDetail handler wired, and the clinic
 * repository / reminder service mocked: auth, clinic scoping, reason and
 * limit handling, and the appointment + delivery context on each row.
 */
class AdminNotificationFollowUpControllerTests {

    private static final String API_KEY = "test-admin-key";
    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID DOCTOR_ID = UUID.randomUUID();
    private static final UUID UNAVAILABILITY_ID = UUID.randomUUID();
    private static final UUID APPOINTMENT_ID = UUID.randomUUID();
    private static final UUID PATIENT_ID = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);
    private static final String BASE = "/api/admin/clinics/" + CLINIC_ID + "/notification-follow-ups";

    private ClinicRepository clinics;
    private NotificationReminderService reminders;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        clinics = mock(ClinicRepository.class);
        reminders = mock(NotificationReminderService.class);
        when(clinics.findActiveById(CLINIC_ID)).thenReturn(Optional.of(
                new Clinic(CLINIC_ID, "Clinic", "pn-1", "+919800000000", ZoneId.of("Asia/Kolkata"), 15)));
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminNotificationFollowUpController(clinics, reminders))
                .setControllerAdvice(new AdminApiExceptionHandler())
                .addInterceptors(new AdminApiKeyInterceptor(
                        new JsonSupport(new ObjectMapper()), API_KEY))
                .build();
    }

    private FollowUp nonResponder() {
        return new FollowUp(FollowUpReason.NON_RESPONDER, CLINIC_ID, UNAVAILABILITY_ID,
                APPOINTMENT_ID, "RESCHEDULE_REQUIRED", 2, PATIENT_ID, "Patient One",
                "+919800000001", DOCTOR_ID, "Dr A", DATE,
                LocalTime.of(9, 0), LocalTime.of(10, 0),
                NotificationOutboxRepository.Status.SENT, 1,
                Instant.parse("2026-12-27T10:00:00Z"), null, null,
                NotificationOutboxRepository.Status.SENT, 1,
                Instant.parse("2026-12-27T13:00:00Z"), null, null);
    }

    private FollowUp failedDelivery() {
        return new FollowUp(FollowUpReason.FAILED_DELIVERY, CLINIC_ID, UNAVAILABILITY_ID,
                UUID.randomUUID(), "RESCHEDULE_REQUIRED", null, UUID.randomUUID(), null,
                "+919800000002", DOCTOR_ID, "Dr A", DATE,
                LocalTime.of(10, 0), LocalTime.of(11, 0),
                NotificationOutboxRepository.Status.FAILED, 5, null,
                "131026", "Undeliverable", null, null, null, null, null);
    }

    @Test
    void listsNonRespondersAndFailedDeliveriesWithContext() throws Exception {
        when(reminders.followUps(CLINIC_ID, null, 100))
                .thenReturn(List.of(nonResponder(), failedDelivery()));

        mvc.perform(get(BASE).header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].reason").value("NON_RESPONDER"))
                .andExpect(jsonPath("$[0].appointmentId").value(APPOINTMENT_ID.toString()))
                .andExpect(jsonPath("$[0].appointmentStatus").value("RESCHEDULE_REQUIRED"))
                .andExpect(jsonPath("$[0].queuePosition").value(2))
                .andExpect(jsonPath("$[0].patientName").value("Patient One"))
                .andExpect(jsonPath("$[0].recipientPhone").value("+919800000001"))
                .andExpect(jsonPath("$[0].doctorName").value("Dr A"))
                .andExpect(jsonPath("$[0].appointmentDate").value(DATE.toString()))
                .andExpect(jsonPath("$[0].initialNotice.status").value("SENT"))
                .andExpect(jsonPath("$[0].initialNotice.sentAt").value("2026-12-27T10:00:00Z"))
                .andExpect(jsonPath("$[0].reminder.status").value("SENT"))
                .andExpect(jsonPath("$[0].reminder.sentAt").value("2026-12-27T13:00:00Z"))
                .andExpect(jsonPath("$[1].reason").value("FAILED_DELIVERY"))
                .andExpect(jsonPath("$[1].initialNotice.status").value("FAILED"))
                .andExpect(jsonPath("$[1].initialNotice.attempts").value(5))
                .andExpect(jsonPath("$[1].initialNotice.lastErrorCode").value("131026"))
                .andExpect(jsonPath("$[1].reminder").value(org.hamcrest.Matchers.nullValue()));
        verify(reminders).followUps(CLINIC_ID, null, 100);
    }

    @Test
    void reasonAndLimitArePassedThrough() throws Exception {
        when(reminders.followUps(CLINIC_ID, FollowUpReason.FAILED_DELIVERY, 50))
                .thenReturn(List.of(failedDelivery()));

        mvc.perform(get(BASE)
                        .param("reason", "FAILED_DELIVERY")
                        .param("limit", "50")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].reason").value("FAILED_DELIVERY"));
        verify(reminders).followUps(CLINIC_ID, FollowUpReason.FAILED_DELIVERY, 50);
    }

    @Test
    void missingOrWrongApiKeyIs401AndServiceIsNotCalled() throws Exception {
        mvc.perform(get(BASE))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(401));
        mvc.perform(get(BASE).header(AdminApiKeyInterceptor.API_KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(reminders);
    }

    @Test
    void unknownClinicIs404() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(clinics.findActiveById(unknown)).thenReturn(Optional.empty());

        mvc.perform(get("/api/admin/clinics/" + unknown + "/notification-follow-ups")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404));
        verifyNoInteractions(reminders);
    }

    @Test
    void invalidReasonAndLimitAre400ProblemJson() throws Exception {
        mvc.perform(get(BASE)
                        .param("reason", "SOMETHING_ELSE")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        when(reminders.followUps(CLINIC_ID, null, 0))
                .thenThrow(new IllegalArgumentException("limit must be between 1 and 500"));
        mvc.perform(get(BASE)
                        .param("limit", "0")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("limit must be between 1 and 500"));

        mvc.perform(get("/api/admin/clinics/not-a-uuid/notification-follow-ups")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isBadRequest());
    }
}
