package com.shivam.doctordesk.portal;

import java.time.Instant;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.Counts;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.InboxStatus;
import com.shivam.doctordesk.portal.PortalHandoffService.HandoffItem;
import com.shivam.doctordesk.portal.PortalHandoffService.InboxView;
import com.shivam.doctordesk.portal.PortalHandoffService.LastMessage;
import com.shivam.doctordesk.portal.PortalHandoffService.MessageView;
import com.shivam.doctordesk.portal.PortalHandoffService.PatientView;
import com.shivam.doctordesk.portal.PortalHandoffService.ReplyView;
import com.shivam.doctordesk.portal.PortalHandoffService.ResolveView;
import com.shivam.doctordesk.portal.PortalHandoffService.ThreadView;
import com.shivam.doctordesk.support.TestJson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Portal handoff inbox HTTP layer (issue #37): endpoint shapes for the
 * frontend, clinic/staff identity from the JWT principal (never the
 * body), the ETag/If-None-Match polling contract (304 on unchanged),
 * 201 vs idempotent-replay 200, and problem+json 400/403/404/409.
 */
class PortalHandoffControllerTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID HANDOFF = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-28T10:00:00Z");

    private PortalHandoffService service;
    private MockMvc mvc;

    private HandoffItem item(InboxStatus status) {
        return new HandoffItem(HANDOFF, UUID.randomUUID(), CLINIC, status,
                status.episodeStatus(), Reason.UNRECOGNISED_TEXT,
                new PatientView(UUID.randomUUID(), "Rahul Sharma", "+919876543210"),
                "Rahul Sharma", "+919876543210",
                new LastMessage("what are your fees?", "INBOUND", "TEXT", T0),
                "what are your fees?", T0,
                T0, T0, T0, 2,
                status == InboxStatus.WAITING ? null : "Riya Reception",
                status == InboxStatus.WAITING ? null : T0,
                status == InboxStatus.WAITING ? null : "Riya Reception",
                status == InboxStatus.RESOLVED ? T0 : null,
                status == InboxStatus.RESOLVED ? "RETURNED_TO_BOT" : null,
                0, null, "Dr A, 28 Dec 2026, 10:00 AM (BOOKED_EXPECTED)",
                status == InboxStatus.RESOLVED ? "IDLE" : "HUMAN_HANDOFF",
                true, T0.plusSeconds(24 * 3600), false, null, T0);
    }

    private void authenticate(ClinicRole role) {
        ClinicPrincipal principal = new ClinicPrincipal(UUID.randomUUID(), CLINIC, role,
                null, "Riya Reception", "riya@test.example");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority(role.authority()))));
    }

    @BeforeEach
    void setUp() {
        service = mock(PortalHandoffService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new PortalHandoffController(service, TestJson.support()))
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
    void listShapeCountsAndStatusFilter() throws Exception {
        when(service.list(any(), eq(InboxStatus.WAITING), eq(100)))
                .thenReturn(new InboxView(List.of(item(InboxStatus.WAITING)),
                        new Counts(1, 2, 3), 5));

        mvc.perform(get("/api/handoffs").param("status", "WAITING"))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andExpect(header().string("Cache-Control", "no-cache"))
                .andExpect(jsonPath("$.pollAfterSeconds").value(5))
                .andExpect(jsonPath("$.counts.waiting").value(1))
                .andExpect(jsonPath("$.counts.inProgress").value(2))
                .andExpect(jsonPath("$.counts.resolved").value(3))
                .andExpect(jsonPath("$.items[0].id").value(HANDOFF.toString()))
                .andExpect(jsonPath("$.items[0].status").value("WAITING"))
                .andExpect(jsonPath("$.items[0].patient.name").value("Rahul Sharma"))
                .andExpect(jsonPath("$.items[0].patientPhone").value("+919876543210"))
                .andExpect(jsonPath("$.items[0].lastMessageText").value("what are your fees?"))
                .andExpect(jsonPath("$.items[0].unreadCount").value(2))
                .andExpect(jsonPath("$.items[0].windowOpen").value(true))
                .andExpect(jsonPath("$.items[0].templateRequired").value(false));

        when(service.list(any(), isNull(), eq(25)))
                .thenReturn(new InboxView(List.of(), new Counts(0, 0, 0), 5));
        mvc.perform(get("/api/handoffs").param("limit", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/handoffs").param("status", "BOGUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void etagPollingReturns304WhenUnchanged() throws Exception {
        when(service.list(any(), isNull(), eq(100)))
                .thenReturn(new InboxView(List.of(item(InboxStatus.WAITING)),
                        new Counts(1, 0, 0), 5));

        MvcResult first = mvc.perform(get("/api/handoffs"))
                .andExpect(status().isOk())
                .andReturn();
        String etag = first.getResponse().getHeader("ETag");
        assertThat(etag).startsWith("\"").endsWith("\"");

        // Exact, weak-prefixed and * all match; body is empty on 304.
        mvc.perform(get("/api/handoffs").header("If-None-Match", etag))
                .andExpect(status().isNotModified())
                .andExpect(header().string("ETag", etag))
                .andExpect(content().string(""));
        mvc.perform(get("/api/handoffs").header("If-None-Match", "W/" + etag))
                .andExpect(status().isNotModified());
        mvc.perform(get("/api/handoffs").header("If-None-Match", "*"))
                .andExpect(status().isNotModified());
        mvc.perform(get("/api/handoffs").header("If-None-Match", "\"stale\""))
                .andExpect(status().isOk());

        // Changed content produces a different ETag.
        when(service.list(any(), isNull(), eq(100)))
                .thenReturn(new InboxView(List.of(item(InboxStatus.IN_PROGRESS)),
                        new Counts(0, 1, 0), 5));
        MvcResult changed = mvc.perform(get("/api/handoffs")
                        .header("If-None-Match", etag))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(changed.getResponse().getHeader("ETag")).isNotEqualTo(etag);
    }

    @Test
    void detailMessagesAndMarkRead() throws Exception {
        when(service.get(any(), eq(HANDOFF))).thenReturn(item(InboxStatus.WAITING));
        mvc.perform(get("/api/handoffs/" + HANDOFF))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andExpect(jsonPath("$.status").value("WAITING"));

        ThreadView thread = new ThreadView(item(InboxStatus.IN_PROGRESS),
                List.of(new MessageView(UUID.randomUUID(), "INBOUND", "PATIENT", null,
                                "TEXT", "what are your fees?", null, "RECEIVED", "wamid-1",
                                null, T0),
                        new MessageView(UUID.randomUUID(), "OUTBOUND", "STAFF",
                                "Riya Reception", "TEXT", "Rs 500.", null, "SENT",
                                "wamid-2", null, T0)),
                false, true, T0.plusSeconds(3600), false, null, 5);
        when(service.messages(any(), eq(HANDOFF), eq(100))).thenReturn(thread);
        MvcResult result = mvc.perform(get("/api/handoffs/" + HANDOFF + "/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handoff.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.messages[0].sender").value("PATIENT"))
                .andExpect(jsonPath("$.messages[1].sender").value("STAFF"))
                .andExpect(jsonPath("$.messages[1].actor").value("Riya Reception"))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andReturn();
        String etag = result.getResponse().getHeader("ETag");
        mvc.perform(get("/api/handoffs/" + HANDOFF + "/messages")
                        .header("If-None-Match", etag))
                .andExpect(status().isNotModified());

        when(service.markRead(any(), eq(HANDOFF))).thenReturn(item(InboxStatus.WAITING));
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/read"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(HANDOFF.toString()));

        mvc.perform(get("/api/handoffs/not-a-uuid")).andExpect(status().isBadRequest());
    }

    @Test
    void replyAndResolveStatusCodesAndIdempotencyHeader() throws Exception {
        ReplyView reply = new ReplyView(item(InboxStatus.IN_PROGRESS), UUID.randomUUID(),
                "Riya Reception", "reply-1", "SENT", "wamid-2", "TEXT",
                true, false, null, false, T0);
        when(service.reply(any(), eq(HANDOFF), eq("Rs 500."), eq("reply-1")))
                .thenReturn(reply);
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/reply")
                        .header("Idempotency-Key", "reply-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        // A body clinic_id is ignored; tenant is the JWT.
                        .content("{\"text\":\"Rs 500.\",\"clinicId\":\"" + UUID.randomUUID()
                                + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.handoff.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.handoff.assignedTo").value("Riya Reception"))
                .andExpect(jsonPath("$.deliveryStatus").value("SENT"))
                .andExpect(jsonPath("$.replayed").value(false));
        verify(service).reply(any(), eq(HANDOFF), eq("Rs 500."), eq("reply-1"));

        ReplyView replay = new ReplyView(item(InboxStatus.IN_PROGRESS), reply.auditId(),
                "Riya Reception", "reply-1", "SENT", "wamid-2", "TEXT",
                true, false, null, true, T0);
        when(service.reply(any(), eq(HANDOFF), eq("Rs 500."), eq("reply-1")))
                .thenReturn(replay);
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/reply")
                        .header("Idempotency-Key", "reply-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Rs 500.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));

        ResolveView resolve = new ResolveView(item(InboxStatus.RESOLVED), UUID.randomUUID(),
                "Riya Reception", "resolve-1", "IDLE", true, "SENT", "wamid-3", "TEXT",
                true, false, null, false, T0);
        when(service.resolve(any(), eq(HANDOFF), eq("resolve-1"))).thenReturn(resolve);
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/resolve")
                        .header("Idempotency-Key", "resolve-1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.handoff.status").value("RESOLVED"))
                .andExpect(jsonPath("$.sessionState").value("IDLE"))
                .andExpect(jsonPath("$.returnedToBot").value(true));

        // Validation: blank/missing text and malformed JSON are 400.
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/reply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/reply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("not-json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void problemJsonFor404403409() throws Exception {
        when(service.get(any(), eq(HANDOFF)))
                .thenThrow(PortalException.notFound("Handoff not found in this clinic."));
        mvc.perform(get("/api/handoffs/" + HANDOFF))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(404));

        when(service.list(any(), isNull(), eq(100)))
                .thenThrow(AuthException.forbidden("Role DOCTOR cannot perform this action."));
        mvc.perform(get("/api/handoffs"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        when(service.resolve(any(), eq(HANDOFF), any()))
                .thenThrow(PortalException.conflict("This handoff is already resolved."));
        mvc.perform(post("/api/handoffs/" + HANDOFF + "/resolve"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.detail").value("This handoff is already resolved."));
    }
}
