package com.shivam.doctordesk.admin;

import java.time.Instant;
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
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Notification;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffContact;
import com.shivam.doctordesk.notification.HandoffNotificationService;

import tools.jackson.databind.ObjectMapper;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Receptionist handoff admin API tests (issue #25) through MockMvc with
 * the real API-key interceptor and ProblemDetail handler wired, and the
 * clinic repository / handoff service mocked: staff-contact config,
 * escalation settings, episode visibility (including failed alerts) and
 * acknowledgement.
 */
class AdminHandoffControllerTests {

    private static final String API_KEY = "test-admin-key";
    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID CONTACT_ID = UUID.randomUUID();
    private static final UUID EPISODE_ID = UUID.randomUUID();
    private static final UUID PATIENT_ID = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-27T10:00:00Z");
    private static final String BASE = "/api/admin/clinics/" + CLINIC_ID;

    private ClinicRepository clinics;
    private HandoffNotificationService handoffs;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        clinics = mock(ClinicRepository.class);
        handoffs = mock(HandoffNotificationService.class);
        when(clinics.findActiveById(CLINIC_ID)).thenReturn(Optional.of(
                new Clinic(CLINIC_ID, "Clinic", "pn-1", "+918000000000", ZoneId.of("Asia/Kolkata"), 15)));
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminHandoffController(clinics, handoffs))
                .setControllerAdvice(new AdminApiExceptionHandler())
                .addInterceptors(new AdminApiKeyInterceptor(
                        new JsonSupport(new ObjectMapper()), API_KEY))
                .build();
    }

    private StaffContact contact() {
        return new StaffContact(CONTACT_ID, CLINIC_ID, "Reception desk", "+919800000099",
                true, T0, T0);
    }

    private Episode episode(EpisodeStatus status) {
        return new Episode(EPISODE_ID, CLINIC_ID, PATIENT_ID, "+919800000001", "Test Patient",
                Reason.UNRECOGNISED_TEXT, "what are your fees?", null, null, status,
                T0, T0, 0, status == EpisodeStatus.OPEN ? T0.plusSeconds(900) : null,
                status == EpisodeStatus.ACKNOWLEDGED ? T0.plusSeconds(60) : null,
                status == EpisodeStatus.ACKNOWLEDGED ? "reception-1" : null,
                status == EpisodeStatus.CLOSED ? T0.plusSeconds(120) : null,
                status == EpisodeStatus.CLOSED ? "PATIENT_LEFT_HANDOFF" : null, T0, T0);
    }

    private Notification failedNotification() {
        return new Notification(UUID.randomUUID(), EPISODE_ID, CLINIC_ID, null, null,
                NotificationKind.INITIAL, 0, "handoff:" + EPISODE_ID + ":initial:0:none",
                NotificationStatus.FAILED, 0, T0, null, null,
                HandoffNotificationService.NO_STAFF_CONTACT_ERROR_CODE,
                "No active staff notification contact configured", T0, T0);
    }

    @Test
    void requiresAdminApiKey() throws Exception {
        mvc.perform(get(BASE + "/handoff-contacts"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(handoffs);
    }

    @Test
    void unknownClinicIs404() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(clinics.findActiveById(unknown)).thenReturn(Optional.empty());
        mvc.perform(get("/api/admin/clinics/" + unknown + "/handoff-episodes")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void addsAndListsStaffContacts() throws Exception {
        when(handoffs.addContact(CLINIC_ID, "Reception desk", "+919800000099")).thenReturn(contact());
        when(handoffs.contacts(CLINIC_ID, true)).thenReturn(List.of(contact()));

        mvc.perform(post(BASE + "/handoff-contacts")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"label\":\"Reception desk\",\"phone\":\"+919800000099\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(CONTACT_ID.toString()))
                .andExpect(jsonPath("$.phone").value("+919800000099"))
                .andExpect(jsonPath("$.active").value(true));

        mvc.perform(get(BASE + "/handoff-contacts?activeOnly=true")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].label").value("Reception desk"));
    }

    @Test
    void invalidContactPhoneIs400() throws Exception {
        when(handoffs.addContact(eq(CLINIC_ID), any(), any()))
                .thenThrow(new IllegalArgumentException("phone must be an international number"));
        mvc.perform(post(BASE + "/handoff-contacts")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"label\":\"Reception\",\"phone\":\"123\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void deactivatesContactAnd404ForUnknown() throws Exception {
        when(handoffs.contact(CLINIC_ID, CONTACT_ID)).thenReturn(Optional.of(contact()));
        mvc.perform(delete(BASE + "/handoff-contacts/" + CONTACT_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNoContent());
        verify(handoffs).deactivateContact(CLINIC_ID, CONTACT_ID);

        UUID unknown = UUID.randomUUID();
        when(handoffs.contact(CLINIC_ID, unknown)).thenReturn(Optional.empty());
        mvc.perform(delete(BASE + "/handoff-contacts/" + unknown)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void readsAndUpdatesEscalationSettings() throws Exception {
        when(handoffs.settings(CLINIC_ID))
                .thenReturn(new HandoffRepository.Settings(CLINIC_ID, 15));
        when(handoffs.updateEscalationMinutes(CLINIC_ID, 10))
                .thenReturn(new HandoffRepository.Settings(CLINIC_ID, 10));

        mvc.perform(get(BASE + "/handoff-settings")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escalationMinutes").value(15));

        mvc.perform(put(BASE + "/handoff-settings")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"escalationMinutes\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escalationMinutes").value(10));

        mvc.perform(put(BASE + "/handoff-settings")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"escalationMinutes\":0}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listsEpisodesWithFailedNotificationVisible() throws Exception {
        when(handoffs.episodes(CLINIC_ID, EpisodeStatus.OPEN, 100))
                .thenReturn(List.of(episode(EpisodeStatus.OPEN)));
        when(handoffs.notifications(EPISODE_ID)).thenReturn(List.of(failedNotification()));

        mvc.perform(get(BASE + "/handoff-episodes?status=OPEN")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].patientName").value("Test Patient"))
                .andExpect(jsonPath("$[0].patientPhone").value("+919800000001"))
                .andExpect(jsonPath("$[0].reason").value("UNRECOGNISED_TEXT"))
                .andExpect(jsonPath("$[0].lastMessageSummary").value("what are your fees?"))
                .andExpect(jsonPath("$[0].notifications[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].notifications[0].lastErrorCode")
                        .value(HandoffNotificationService.NO_STAFF_CONTACT_ERROR_CODE));
    }

    @Test
    void episodeDetailIncludesStaffActionAudit() throws Exception {
        when(handoffs.episode(CLINIC_ID, EPISODE_ID))
                .thenReturn(Optional.of(episode(EpisodeStatus.ACKNOWLEDGED)));
        when(handoffs.notifications(EPISODE_ID)).thenReturn(List.of());
        when(handoffs.staffActions(EPISODE_ID)).thenReturn(List.of(new StaffAction(
                UUID.randomUUID(), CLINIC_ID, UUID.randomUUID(), EPISODE_ID, "+919800000001",
                StaffActionKind.TAKEOVER, "reception-1", "key-1", null, null,
                StaffActionStatus.RECORDED, null, null, null, T0, T0, null)));

        mvc.perform(get(BASE + "/handoff-episodes/" + EPISODE_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.staffActions[0].action").value("TAKEOVER"))
                .andExpect(jsonPath("$.staffActions[0].actor").value("reception-1"));
    }

    @Test
    void acknowledgesEpisodeWithActor() throws Exception {
        when(handoffs.episode(CLINIC_ID, EPISODE_ID))
                .thenReturn(Optional.of(episode(EpisodeStatus.OPEN)));
        when(handoffs.acknowledge(CLINIC_ID, EPISODE_ID, "reception-1"))
                .thenReturn(Optional.of(episode(EpisodeStatus.ACKNOWLEDGED)));
        when(handoffs.notifications(EPISODE_ID)).thenReturn(List.of());

        mvc.perform(post(BASE + "/handoff-episodes/" + EPISODE_ID + "/acknowledge")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.acknowledgedBy").value("reception-1"));
    }

    @Test
    void acknowledgingClosedEpisodeIs409AndUnknownIs404() throws Exception {
        when(handoffs.episode(CLINIC_ID, EPISODE_ID))
                .thenReturn(Optional.of(episode(EpisodeStatus.CLOSED)));
        mvc.perform(post(BASE + "/handoff-episodes/" + EPISODE_ID + "/acknowledge")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isConflict());

        UUID unknown = UUID.randomUUID();
        when(handoffs.episode(CLINIC_ID, unknown)).thenReturn(Optional.empty());
        mvc.perform(post(BASE + "/handoff-episodes/" + unknown + "/acknowledge")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }
}
