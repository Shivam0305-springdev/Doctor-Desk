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
import com.shivam.doctordesk.handoff.HandoffSessionNotFoundException;
import com.shivam.doctordesk.handoff.StaffHandoffService;
import com.shivam.doctordesk.handoff.StaffHandoffService.QueueItem;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReplyResult;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReturnResult;
import com.shivam.doctordesk.handoff.StaffHandoffService.TakeoverResult;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.QueueEntry;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;

import tools.jackson.databind.ObjectMapper;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Staff handoff queue admin API tests (issue #26) through MockMvc with
 * the real API-key interceptor and ProblemDetail handler wired, and the
 * clinic repository / staff service mocked: queue shape, takeover,
 * reply, return-to-bot, audit, and the 400/401/404/409 mappings.
 */
class AdminStaffHandoffControllerTests {

    private static final String API_KEY = "test-admin-key";
    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID SESSION_ID = UUID.randomUUID();
    private static final UUID EPISODE_ID = UUID.randomUUID();
    private static final UUID PATIENT_ID = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-27T10:00:00Z");
    private static final String BASE = "/api/admin/clinics/" + CLINIC_ID + "/handoff-queue";
    private static final Clinic CLINIC = new Clinic(CLINIC_ID, "Clinic", "pn-1",
            "+918000000000", ZoneId.of("Asia/Kolkata"), 15);

    private ClinicRepository clinics;
    private StaffHandoffService staff;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        clinics = mock(ClinicRepository.class);
        staff = mock(StaffHandoffService.class);
        when(clinics.findActiveById(CLINIC_ID)).thenReturn(Optional.of(CLINIC));
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminStaffHandoffController(clinics, staff))
                .setControllerAdvice(new AdminApiExceptionHandler())
                .addInterceptors(new AdminApiKeyInterceptor(
                        new JsonSupport(new ObjectMapper()), API_KEY))
                .build();
    }

    private QueueItem queueItem() {
        QueueEntry entry = new QueueEntry(SESSION_ID, CLINIC_ID, PATIENT_ID, "Test Patient",
                "+919800000001", EPISODE_ID, EpisodeStatus.OPEN, Reason.UNRECOGNISED_TEXT,
                T0.minusSeconds(1200), "what are your fees?", "TEXT", T0.minusSeconds(1200),
                T0.minusSeconds(1200), null, "Dr A, 28 Dec 2026 (BOOKED_EXPECTED)",
                null, null, 1, 3, T0.minusSeconds(1200));
        return new QueueItem(entry, true, T0.plusSeconds(24 * 3600 - 1200));
    }

    private StaffAction audit(StaffActionKind action, StaffActionStatus status) {
        return new StaffAction(UUID.randomUUID(), CLINIC_ID, SESSION_ID, EPISODE_ID,
                "+919800000001", action, "reception-1", "key-1",
                action == StaffActionKind.TAKEOVER ? null : "staff-reply:" + SESSION_ID + ":key-1",
                action == StaffActionKind.TAKEOVER ? null : UUID.randomUUID(),
                status, action == StaffActionKind.STAFF_REPLY ? "Hello" : null,
                null, null, T0, T0, status == StaffActionStatus.SENT ? T0 : null);
    }

    @Test
    void requiresAdminApiKey() throws Exception {
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        verifyNoInteractions(staff);
    }

    @Test
    void unknownClinicIs404() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(clinics.findActiveById(unknown)).thenReturn(Optional.empty());
        mvc.perform(get("/api/admin/clinics/" + unknown + "/handoff-queue")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void listsQueueOldestFirstShape() throws Exception {
        when(staff.queue(CLINIC_ID, 100)).thenReturn(List.of(queueItem()));

        mvc.perform(get(BASE).header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].sessionId").value(SESSION_ID.toString()))
                .andExpect(jsonPath("$[0].patientName").value("Test Patient"))
                .andExpect(jsonPath("$[0].patientPhone").value("+919800000001"))
                .andExpect(jsonPath("$[0].reason").value("UNRECOGNISED_TEXT"))
                .andExpect(jsonPath("$[0].waitingSince").value("2026-12-27T09:40:00Z"))
                .andExpect(jsonPath("$[0].lastMessage").value("what are your fees?"))
                .andExpect(jsonPath("$[0].appointmentSummary").value("Dr A, 28 Dec 2026 (BOOKED_EXPECTED)"))
                .andExpect(jsonPath("$[0].windowOpen").value(true))
                .andExpect(jsonPath("$[0].sessionVersion").value(3));
    }

    @Test
    void takeoverReturns201AndReplay200() throws Exception {
        StaffAction audit = audit(StaffActionKind.TAKEOVER, StaffActionStatus.RECORDED);
        when(staff.takeover(CLINIC, SESSION_ID, "reception-1", "key-1"))
                .thenReturn(new TakeoverResult(queueItem(), audit, "HUMAN_HANDOFF", false))
                .thenReturn(new TakeoverResult(queueItem(), audit, "HUMAN_HANDOFF", true));

        mvc.perform(post(BASE + "/" + SESSION_ID + "/takeover")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1")
                        .header("Idempotency-Key", "key-1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.audit.action").value("TAKEOVER"))
                .andExpect(jsonPath("$.audit.actor").value("reception-1"))
                .andExpect(jsonPath("$.replayed").value(false));

        mvc.perform(post(BASE + "/" + SESSION_ID + "/takeover")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1")
                        .header("Idempotency-Key", "key-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));
    }

    @Test
    void replyReturnsDeliveryTracking() throws Exception {
        StaffAction audit = audit(StaffActionKind.STAFF_REPLY, StaffActionStatus.SENT);
        when(staff.reply(CLINIC, SESSION_ID, "reception-1", "Hello", "key-1"))
                .thenReturn(new ReplyResult(audit, "SENT", "wamid-1", "TEXT", true, false));

        mvc.perform(post(BASE + "/" + SESSION_ID + "/reply")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1")
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Hello\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.audit.status").value("SENT"))
                .andExpect(jsonPath("$.deliveryStatus").value("SENT"))
                .andExpect(jsonPath("$.wamid").value("wamid-1"))
                .andExpect(jsonPath("$.messageKind").value("TEXT"))
                .andExpect(jsonPath("$.windowOpen").value(true));
    }

    @Test
    void replyValidationAndMissingActorAre400() throws Exception {
        mvc.perform(post(BASE + "/" + SESSION_ID + "/reply")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"  \"}"))
                .andExpect(status().isBadRequest());

        when(staff.reply(eq(CLINIC), eq(SESSION_ID), eq(null), eq("Hello"), any()))
                .thenThrow(new IllegalArgumentException(
                        "X-Admin-Actor header naming the staff member is required"));
        mvc.perform(post(BASE + "/" + SESSION_ID + "/reply")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Hello\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(
                        "X-Admin-Actor header naming the staff member is required"));
    }

    @Test
    void returnToBotReturnsIdleState() throws Exception {
        StaffAction audit = audit(StaffActionKind.RETURN_TO_BOT, StaffActionStatus.SENT);
        when(staff.returnToBot(CLINIC, SESSION_ID, "reception-1", "key-1"))
                .thenReturn(new ReturnResult(audit, "IDLE", "SENT", "wamid-2", "TEXT", true, false));

        mvc.perform(post(BASE + "/" + SESSION_ID + "/return-to-bot")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1")
                        .header("Idempotency-Key", "key-1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sessionState").value("IDLE"))
                .andExpect(jsonPath("$.audit.action").value("RETURN_TO_BOT"));
    }

    @Test
    void unknownSessionIs404AndNotInHandoffIs409() throws Exception {
        when(staff.takeover(eq(CLINIC), eq(SESSION_ID), any(), any()))
                .thenThrow(new HandoffSessionNotFoundException("handoff session not found in clinic"));
        mvc.perform(post(BASE + "/" + SESSION_ID + "/takeover")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1"))
                .andExpect(status().isNotFound());

        when(staff.returnToBot(eq(CLINIC), eq(SESSION_ID), any(), any()))
                .thenThrow(new IllegalStateException("session is not in human handoff (state IDLE)"));
        mvc.perform(post(BASE + "/" + SESSION_ID + "/return-to-bot")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .header("X-Admin-Actor", "reception-1"))
                .andExpect(status().isConflict());
    }

    @Test
    void auditTrailListsActions() throws Exception {
        when(staff.auditTrail(CLINIC_ID, SESSION_ID)).thenReturn(List.of(
                audit(StaffActionKind.TAKEOVER, StaffActionStatus.RECORDED),
                audit(StaffActionKind.STAFF_REPLY, StaffActionStatus.SENT),
                audit(StaffActionKind.RETURN_TO_BOT, StaffActionStatus.SENT)));

        mvc.perform(get(BASE + "/" + SESSION_ID + "/audit")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").value("TAKEOVER"))
                .andExpect(jsonPath("$[1].action").value("STAFF_REPLY"))
                .andExpect(jsonPath("$[1].messageText").value("Hello"))
                .andExpect(jsonPath("$[2].action").value("RETURN_TO_BOT"))
                .andExpect(jsonPath("$[2].actor").value("reception-1"));
    }
}
