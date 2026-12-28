package com.shivam.doctordesk.handoff;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.conversation.ConversationService;
import com.shivam.doctordesk.conversation.HandoffNotifier;
import com.shivam.doctordesk.handoff.StaffHandoffService.QueueItem;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReplyResult;
import com.shivam.doctordesk.handoff.StaffHandoffService.ReturnResult;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Patient;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionStatus;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.ChatSession;
import com.shivam.doctordesk.support.TestJson;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;
import com.shivam.doctordesk.whatsapp.outbound.StaffReplyTemplate;
import com.shivam.doctordesk.whatsapp.outbound.WhatsAppClient;
import com.shivam.doctordesk.whatsapp.outbound.WhatsAppClient.SendResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #26 against H2 (PostgreSQL mode) with DDL mirroring migrations
 * V2/V3/V12/V13: the queue lists only HUMAN_HANDOFF sessions oldest
 * first, staff replies are delivered through the real idempotent
 * OutboundMessenger and tracked in the outbound log + audit trail,
 * return-to-bot resumes booking, the patient menu exit still works, and
 * staff actions racing patient messages / each other neither lose
 * messages nor double-send. No real send happens in tests: the Meta
 * client is mocked, and two thin fakes stand in only where production
 * SQL uses PostgreSQL grammar H2 cannot parse ({@code ON CONFLICT
 * (target)} / {@code RETURNING} in the outbound insert and session
 * insert-if-absent) — they mirror the same idempotency/locking semantics
 * against the real tables, and OutboundMessenger itself is covered by
 * OutboundMessengerUnitTests.
 */
class StaffHandoffTests {

    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID OTHER_CLINIC_ID = UUID.randomUUID();
    private static final String PHONE = "+919800000001";
    private static final String PHONE2 = "+919800000002";
    // Relative to now: ConversationService applies its 12-hour handoff
    // timeout against the real clock, so a fixed calendar date turns
    // this suite into a time bomb the next day (found 2026-12-28, #59).
    private static final Instant T0 = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private static final Clinic CLINIC = new Clinic(CLINIC_ID, "Test Clinic", "pnid-1",
            "+918000000000", ZoneId.of("Asia/Kolkata"), 15);

    private JdbcClient jdbc;
    private HandoffRepository handoffs;
    private SessionRepository sessions;
    private MessageLogRepository messageLog;
    private WhatsAppClient whatsApp;
    private OutboundMessenger messenger;
    private AtomicInteger sendCount;
    private StaffHandoffService staff;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:staff-handoff-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        jdbc.sql("""
                        INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins)
                        VALUES (:id, 'Test Clinic', 'pnid-1', '+918000000000', 'Asia/Kolkata', 15)
                        """).param("id", CLINIC_ID).update();
        jdbc.sql("""
                        INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins)
                        VALUES (:id, 'Other Clinic', 'pnid-2', '+918000000001', 'Asia/Kolkata', 15)
                        """).param("id", OTHER_CLINIC_ID).update();

        handoffs = new HandoffRepository(jdbc);
        sessions = new TestSessionRepository(jdbc);
        messageLog = new MessageLogRepository(jdbc);
        whatsApp = mock(WhatsAppClient.class);
        sendCount = new AtomicInteger();
        when(whatsApp.send(anyString(), anyString())).thenAnswer(invocation ->
                new SendResult(true, "wamid-out-" + sendCount.incrementAndGet(), null, null));
        messenger = fakeMessenger();
        DataSourceTransactionManager transactionManager =
                new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(transactionManager);
        staff = new StaffHandoffService(handoffs, sessions, messageLog, messenger,
                new StaffReplyTemplate(null, null), Clock.fixed(T0, ZoneId.of("UTC")),
                transactionManager);
    }

    // ------------------------------------------------------------ seeding

    private UUID seedPatient(UUID clinicId, String phone, String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, full_name) VALUES (:id, :c, :p, :n)")
                .param("id", id).param("c", clinicId).param("p", phone).param("n", name).update();
        return id;
    }

    private UUID seedSession(UUID clinicId, String phone, String state, Instant updatedAt) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_chat_sessions (id, clinic_id, patient_phone, state, context_json, version, created_at, updated_at)
                        VALUES (:id, :c, :p, :state, CAST('{}' AS jsonb), 3, :at, :at)
                        """)
                .param("id", id).param("c", clinicId).param("p", phone).param("state", state)
                .param("at", Timestamp.from(updatedAt)).update();
        return id;
    }

    private UUID seedEpisode(UUID clinicId, UUID patientId, String phone, String reason,
                             String status, Instant openedAt, String summary,
                             String appointmentSummary) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_handoff_episodes
                            (id, clinic_id, patient_id, patient_phone, patient_name, reason,
                             last_message_summary, appointment_summary, status, opened_at,
                             last_patient_message_at, next_escalation_at, created_at, updated_at)
                        VALUES (:id, :c, :patient, :phone, 'Test Patient', :reason, :summary,
                                :appt, :status, :opened, :opened, :next, :opened, :opened)
                        """)
                .param("id", id).param("c", clinicId).param("patient", patientId).param("phone", phone)
                .param("reason", reason).param("summary", summary).param("appt", appointmentSummary)
                .param("status", status).param("opened", Timestamp.from(openedAt))
                .param("next", "OPEN".equals(status)
                        ? Timestamp.from(openedAt.plus(Duration.ofMinutes(15))) : null)
                .update();
        return id;
    }

    private void seedInbound(UUID clinicId, String phone, String text, Instant receivedAt) {
        jdbc.sql("""
                        INSERT INTO t_inbound_messages (id, clinic_id, wamid, from_phone, msg_type, text_body, received_at)
                        VALUES (:id, :c, :w, :p, 'TEXT', :text, :at)
                        """)
                .param("id", UUID.randomUUID()).param("c", clinicId)
                .param("w", "wamid-in-" + UUID.randomUUID()).param("p", phone)
                .param("text", text).param("at", Timestamp.from(receivedAt)).update();
    }

    /** One waiting patient: session + patient + episode + triggering message. */
    private UUID seedWaiting(String phone, Instant openedAt) {
        UUID patientId = seedPatient(CLINIC_ID, phone, "Test Patient");
        UUID sessionId = seedSession(CLINIC_ID, phone, "HUMAN_HANDOFF", openedAt);
        seedEpisode(CLINIC_ID, patientId, phone, "UNRECOGNISED_TEXT", "OPEN", openedAt,
                "what are your fees?", "Dr A, 28 Dec 2026, 10:00 AM - 11:00 AM (BOOKED_EXPECTED)");
        seedInbound(CLINIC_ID, phone, "what are your fees?", openedAt);
        return sessionId;
    }

    private String sessionState(UUID sessionId) {
        return jdbc.sql("SELECT state FROM t_chat_sessions WHERE id = :id")
                .param("id", sessionId).query(String.class).single();
    }

    // ------------------------------------------------------------ queue

    @Test
    void queueListsOnlyHandoffSessionsOldestFirstWithContext() {
        UUID newer = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(10)));
        UUID older = seedWaiting(PHONE2, T0.minus(Duration.ofMinutes(40)));
        // Follow-up during handoff becomes the last message shown.
        seedInbound(CLINIC_ID, PHONE2, "any update please?", T0.minus(Duration.ofMinutes(5)));
        // Not queued: idle/booked sessions, another clinic's handoff, and an
        // emergency episode whose session never entered handoff.
        seedSession(CLINIC_ID, "+919800000003", "IDLE", T0);
        seedSession(CLINIC_ID, "+919800000004", "BOOKED_EXPECTED", T0);
        UUID otherPatient = seedPatient(OTHER_CLINIC_ID, PHONE, "Other");
        seedSession(OTHER_CLINIC_ID, PHONE, "HUMAN_HANDOFF", T0.minus(Duration.ofHours(2)));
        UUID emergencyPatient = seedPatient(CLINIC_ID, "+919800000005", "Emergency");
        seedSession(CLINIC_ID, "+919800000005", "IDLE", T0);
        seedEpisode(CLINIC_ID, emergencyPatient, "+919800000005", "EMERGENCY", "OPEN", T0,
                "chest pain", null);
        assertThat(otherPatient).isNotNull();

        List<QueueItem> queue = staff.queue(CLINIC_ID, 100);

        assertThat(queue).hasSize(2);
        assertThat(queue.get(0).entry().sessionId()).isEqualTo(older);
        assertThat(queue.get(1).entry().sessionId()).isEqualTo(newer);
        QueueItem first = queue.get(0);
        assertThat(first.entry().patientName()).isEqualTo("Test Patient");
        assertThat(first.entry().patientPhone()).isEqualTo(PHONE2);
        assertThat(first.entry().reason().name()).isEqualTo("UNRECOGNISED_TEXT");
        assertThat(first.entry().waitingSince()).isEqualTo(T0.minus(Duration.ofMinutes(40)));
        assertThat(first.entry().lastMessage()).isEqualTo("any update please?");
        assertThat(first.entry().appointmentSummary()).contains("Dr A");
        assertThat(first.entry().episodeStatus()).isEqualTo(EpisodeStatus.OPEN);
        assertThat(first.windowOpen()).isTrue();
        assertThat(first.windowExpiresAt())
                .isEqualTo(T0.minus(Duration.ofMinutes(5)).plus(Duration.ofHours(24)));
    }

    @Test
    void queueIncludesLegacySessionWithoutEpisode() {
        UUID sessionId = seedSession(CLINIC_ID, PHONE, "HUMAN_HANDOFF",
                T0.minus(Duration.ofHours(1)));
        seedInbound(CLINIC_ID, PHONE, "please help", T0.minus(Duration.ofHours(1)));

        List<QueueItem> queue = staff.queue(CLINIC_ID, 100);

        assertThat(queue).hasSize(1);
        assertThat(queue.get(0).entry().sessionId()).isEqualTo(sessionId);
        assertThat(queue.get(0).entry().episodeId()).isNull();
        assertThat(queue.get(0).entry().reason()).isNull();
        assertThat(queue.get(0).entry().lastMessage()).isEqualTo("please help");
        assertThat(queue.get(0).entry().waitingSince()).isEqualTo(T0.minus(Duration.ofHours(1)));
    }

    // ------------------------------------------------------------ takeover + reply

    @Test
    void takeoverAcknowledgesEpisodeAndIsAuditedIdempotently() {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));

        var result = staff.takeover(CLINIC, sessionId, "reception-1", "take-1");
        var replay = staff.takeover(CLINIC, sessionId, "reception-1", "take-1");

        assertThat(result.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.audit().id()).isEqualTo(result.audit().id());
        assertThat(result.item().entry().episodeStatus()).isEqualTo(EpisodeStatus.ACKNOWLEDGED);
        assertThat(result.item().entry().acknowledgedBy()).isEqualTo("reception-1");
        Episode episode = handoffs.findLiveEpisode(CLINIC_ID, PHONE).orElseThrow();
        assertThat(episode.nextEscalationAt()).isNull();
        List<StaffAction> audit = staff.auditTrail(CLINIC_ID, sessionId);
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).action()).isEqualTo(StaffActionKind.TAKEOVER);
        assertThat(audit.get(0).actor()).isEqualTo("reception-1");
        assertThat(audit.get(0).createdAt()).isEqualTo(T0);
        assertThat(audit.get(0).status()).isEqualTo(StaffActionStatus.RECORDED);
    }

    @Test
    void staffReplyIsDeliveredTrackedAndIdempotent() {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));

        ReplyResult result = staff.reply(CLINIC, sessionId, "reception-1",
                "Hello, the consultation fee is Rs 500.", "reply-1");
        ReplyResult replay = staff.reply(CLINIC, sessionId, "reception-1",
                "Hello, the consultation fee is Rs 500.", "reply-1");

        assertThat(result.audit().status()).isEqualTo(StaffActionStatus.SENT);
        assertThat(result.deliveryStatus()).isEqualTo("SENT");
        assertThat(result.wamid()).isEqualTo("wamid-out-1");
        assertThat(result.messageKind()).isEqualTo("TEXT");
        assertThat(result.windowOpen()).isTrue();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.audit().id()).isEqualTo(result.audit().id());
        // Exactly one WhatsApp send and one outbound row, linked from audit.
        verify(whatsApp, times(1)).send(eq("pnid-1"), anyString());
        var outbound = messageLog.findOutbound(CLINIC_ID, "staff-reply:" + sessionId + ":reply-1")
                .orElseThrow();
        assertThat(outbound.status()).isEqualTo("SENT");
        assertThat(result.audit().outboundMessageId()).isEqualTo(outbound.id());
        String payload = jdbc.sql("SELECT CAST(payload_json AS text) FROM t_outbound_messages WHERE id = :id")
                .param("id", outbound.id()).query(String.class).single();
        assertThat(payload).contains("consultation fee is Rs 500").contains("919800000001");
        // First reply implicitly took over the open episode, audited in order.
        List<StaffAction> audit = staff.auditTrail(CLINIC_ID, sessionId);
        assertThat(audit).extracting(StaffAction::action)
                .containsExactly(StaffActionKind.TAKEOVER, StaffActionKind.STAFF_REPLY);
        assertThat(audit).allSatisfy(a -> assertThat(a.actor()).isEqualTo("reception-1"));
        assertThat(handoffs.findLiveEpisode(CLINIC_ID, PHONE).orElseThrow().status())
                .isEqualTo(EpisodeStatus.ACKNOWLEDGED);
        // Same key with different text is a conflict, never a second send.
        assertThatThrownBy(() -> staff.reply(CLINIC, sessionId, "reception-1",
                "different text", "reply-1"))
                .isInstanceOf(IllegalStateException.class);
        verify(whatsApp, times(1)).send(anyString(), anyString());
    }

    @Test
    void failedStaffReplyIsRecordedAndRetryableWithSameKey() {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        when(whatsApp.send(anyString(), anyString()))
                .thenReturn(new SendResult(false, null, "131047", "Re-engagement message"))
                .thenReturn(new SendResult(true, "wamid-out-retry", null, null));

        ReplyResult failed = staff.reply(CLINIC, sessionId, "reception-1", "Hello", "reply-2");
        ReplyResult retried = staff.reply(CLINIC, sessionId, "reception-1", "Hello", "reply-2");

        assertThat(failed.audit().status()).isEqualTo(StaffActionStatus.FAILED);
        assertThat(failed.deliveryStatus()).isEqualTo("FAILED");
        assertThat(failed.audit().errorCode()).isEqualTo("131047");
        assertThat(retried.audit().status()).isEqualTo(StaffActionStatus.SENT);
        assertThat(retried.wamid()).isEqualTo("wamid-out-retry");
        assertThat(retried.audit().id()).isEqualTo(failed.audit().id());
        // One outbound row, reclaimed for the retry.
        Long outboundRows = jdbc.sql("SELECT COUNT(*) FROM t_outbound_messages")
                .query(Long.class).single();
        assertThat(outboundRows).isEqualTo(1L);
    }

    @Test
    void staffReplyOutside24HourWindowUsesTemplate() {
        UUID patientId = seedPatient(CLINIC_ID, PHONE, "Test Patient");
        UUID sessionId = seedSession(CLINIC_ID, PHONE, "HUMAN_HANDOFF",
                T0.minus(Duration.ofHours(30)));
        seedEpisode(CLINIC_ID, patientId, PHONE, "RECEPTION_COMMAND", "OPEN",
                T0.minus(Duration.ofHours(30)), "Tapped the Reception option", null);
        seedInbound(CLINIC_ID, PHONE, "reception", T0.minus(Duration.ofHours(30)));

        assertThat(staff.queue(CLINIC_ID, 10).get(0).windowOpen()).isFalse();
        ReplyResult result = staff.reply(CLINIC, sessionId, "reception-1",
                "Sorry for the delay.\nWe are open till 9 PM.", "reply-3");

        assertThat(result.messageKind()).isEqualTo("TEMPLATE");
        assertThat(result.windowOpen()).isFalse();
        assertThat(result.audit().status()).isEqualTo(StaffActionStatus.SENT);
        String payload = jdbc.sql("SELECT CAST(payload_json AS text) FROM t_outbound_messages")
                .query(String.class).single();
        assertThat(payload).contains("handoff_staff_reply_v1")
                .contains("Test Clinic")
                .contains("Sorry for the delay. We are open till 9 PM.");
    }

    // ------------------------------------------------------------ return to bot

    @Test
    void returnToBotResumesBookingAndAudits() {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        staff.takeover(CLINIC, sessionId, "reception-1", "take-9");

        ReturnResult result = staff.returnToBot(CLINIC, sessionId, "reception-1", "return-1");
        ReturnResult replay = staff.returnToBot(CLINIC, sessionId, "reception-1", "return-1");

        assertThat(result.sessionState()).isEqualTo("IDLE");
        assertThat(result.audit().status()).isEqualTo(StaffActionStatus.SENT);
        assertThat(replay.replayed()).isTrue();
        verify(whatsApp, times(1)).send(anyString(), anyString());
        String payload = jdbc.sql("SELECT CAST(payload_json AS text) FROM t_outbound_messages")
                .query(String.class).single();
        assertThat(payload).contains("You're back with the booking assistant");
        assertThat(sessionState(sessionId)).isEqualTo("IDLE");
        assertThat(staff.queue(CLINIC_ID, 100)).isEmpty();
        Episode episode = handoffs.listEpisodes(CLINIC_ID, null, 10).get(0);
        assertThat(episode.status()).isEqualTo(EpisodeStatus.CLOSED);
        assertThat(episode.closeReason()).isEqualTo("RETURNED_TO_BOT");
        assertThat(staff.auditTrail(CLINIC_ID, sessionId))
                .extracting(StaffAction::action)
                .containsExactly(StaffActionKind.TAKEOVER, StaffActionKind.RETURN_TO_BOT);

        // Booking resumes end to end through the real conversation flow.
        List<OutMsg> out = patientSays("book appointment");
        assertThat(out).isNotEmpty();
        assertThat(sessionState(sessionId)).isEqualTo("AWAITING_DATE");
    }

    @Test
    void patientMenuExitStillLeavesHandoff() {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));

        List<OutMsg> out = patientSays("menu");

        assertThat(out).isNotEmpty();
        assertThat(sessionState(sessionId)).isEqualTo("IDLE");
        assertThat(staff.queue(CLINIC_ID, 100)).isEmpty();
    }

    @Test
    void staffActionsValidateActorSessionAndState() {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        assertThatThrownBy(() -> staff.reply(CLINIC, sessionId, " ", "hi", "k1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("X-Admin-Actor");
        assertThatThrownBy(() -> staff.reply(CLINIC, UUID.randomUUID(), "reception-1", "hi", "k2"))
                .isInstanceOf(HandoffSessionNotFoundException.class);
        UUID idle = seedSession(CLINIC_ID, PHONE2, "IDLE", T0);
        assertThatThrownBy(() -> staff.returnToBot(CLINIC, idle, "reception-1", "k3"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not in human handoff");
        assertThatThrownBy(() -> staff.reply(CLINIC, sessionId, "reception-1", "hi", "bad key!"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------ races

    @Test
    void returnRacingPatientMessageLosesNothingAndSendsOneNotice() throws Exception {
        // ConversationService reads the real clock for the 12h handoff
        // timeout, so seed relative to now — a fixed date turns this into
        // a time-bomb once real time passes T0 + 12h (CI broke 28 Dec).
        UUID sessionId = seedWaiting(PHONE, Instant.now().minus(Duration.ofMinutes(20)));
        CountDownLatch patientInsideTx = new CountDownLatch(1);
        CountDownLatch releasePatient = new CountDownLatch(1);
        HandoffNotifier notifier = mock(HandoffNotifier.class);
        doAnswer(invocation -> {
            patientInsideTx.countDown();
            assertThat(releasePatient.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(notifier).patientMessagedDuringHandoff(any(), anyString());
        ConversationService racing = conversationService(notifier);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // Patient message first: it holds the session lock inside its
            // transaction (bot silent during handoff).
            Future<List<OutMsg>> patient = executor.submit(() -> tx.execute(status ->
                    racing.handle(CLINIC, new InboundMessage("wamid-race-1", PHONE,
                            Kind.TEXT, "anyone there?", null, "TEXT"))));
            assertThat(patientInsideTx.await(10, TimeUnit.SECONDS)).isTrue();
            // Staff return must wait for the lock, not race past it.
            Future<ReturnResult> returned = executor.submit(() ->
                    staff.returnToBot(CLINIC, sessionId, "reception-1", "return-race"));
            Thread.sleep(400);
            assertThat(returned.isDone()).isFalse();
            releasePatient.countDown();

            assertThat(patient.get(15, TimeUnit.SECONDS)).isEmpty();
            ReturnResult result = returned.get(15, TimeUnit.SECONDS);
            assertThat(result.audit().status()).isEqualTo(StaffActionStatus.SENT);
        } finally {
            executor.shutdownNow();
        }
        // The patient message was recorded, exactly one notice was sent,
        // and the session is back with the bot.
        Long inbound = jdbc.sql("SELECT COUNT(*) FROM t_inbound_messages WHERE wamid = 'wamid-race-1'")
                .query(Long.class).single();
        assertThat(inbound).isEqualTo(1L);
        verify(whatsApp, times(1)).send(anyString(), anyString());
        assertThat(sessionState(sessionId)).isEqualTo("IDLE");
    }

    @Test
    void doubleReturnRaceSendsExactlyOneNotice() throws Exception {
        UUID sessionId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Object> first = executor.submit(() -> returnOutcome(sessionId, "return-a"));
            Future<Object> second = executor.submit(() -> returnOutcome(sessionId, "return-b"));
            List<Object> outcomes = List.of(first.get(15, TimeUnit.SECONDS),
                    second.get(15, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(o -> o instanceof ReturnResult)).hasSize(1);
            assertThat(outcomes.stream().filter(o -> o instanceof IllegalStateException)).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
        verify(whatsApp, times(1)).send(anyString(), anyString());
        assertThat(sessionState(sessionId)).isEqualTo("IDLE");
        assertThat(staff.auditTrail(CLINIC_ID, sessionId))
                .filteredOn(a -> a.action() == StaffActionKind.RETURN_TO_BOT)
                .hasSize(1);
    }

    private Object returnOutcome(UUID sessionId, String key) {
        try {
            return staff.returnToBot(CLINIC, sessionId, "reception-1", key);
        } catch (IllegalStateException e) {
            return e;
        }
    }

    // ------------------------------------------------------------ conversation helper

    private ConversationService conversationService() {
        return conversationService(mock(HandoffNotifier.class));
    }

    private ConversationService conversationService(HandoffNotifier notifier) {
        ClinicRepository clinics = mock(ClinicRepository.class);
        UUID doctorId = UUID.randomUUID();
        when(clinics.findActiveDoctors(CLINIC_ID))
                .thenReturn(List.of(new Doctor(doctorId, "Dr A", "General")));
        BookingRepository booking = mock(BookingRepository.class);
        when(booking.resolvePatient(eq(CLINIC_ID), anyString(), any()))
                .thenReturn(new Patient(UUID.randomUUID(), "Test Patient", "WHATSAPP_PROFILE"));
        when(booking.upcomingForPatient(eq(CLINIC_ID), any(), any())).thenReturn(List.of());
        when(booking.findBookableDates(eq(CLINIC_ID), eq(doctorId), any(), any(), any()))
                .thenReturn(List.of(LocalDate.now(ZoneId.of("Asia/Kolkata"))));
        return new ConversationService(clinics, booking, sessions, fakeMessageLog(),
                mock(BookingService.class), notifier,
                mock(com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.class),
                TestJson.support());
    }

    private List<OutMsg> patientSays(String text) {
        ConversationService conversation = conversationService();
        return tx.execute(status -> conversation.handle(CLINIC,
                new InboundMessage("wamid-" + UUID.randomUUID(), PHONE, Kind.TEXT, text, null, "TEXT")));
    }

    // ------------------------------------------------------------ H2-grammar fakes

    /**
     * Mirrors OutboundMessenger + MessageLogRepository.insertOutboundPending
     * against the real outbound table (PENDING row, idempotent skip,
     * FAILED reclaim, SENT/FAILED outcome), because the production
     * ON CONFLICT ... RETURNING insert does not parse on H2.
     */
    private OutboundMessenger fakeMessenger() {
        OutboundMessenger fake = mock(OutboundMessenger.class);
        when(fake.send(any(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            Clinic clinic = invocation.getArgument(0);
            String toPhone = invocation.getArgument(1);
            String key = invocation.getArgument(2);
            OutMsg msg = invocation.getArgument(3);
            String payload = TestJson.support().toJson(
                    Map.of("to", toPhone, "content", msg.content()));
            var existing = messageLog.findOutbound(clinic.id(), key);
            UUID rowId;
            if (existing.isPresent() && !"FAILED".equals(existing.get().status())) {
                return SendOutcome.alreadyRecorded();
            } else if (existing.isPresent()) {
                rowId = existing.get().id();
                jdbc.sql("""
                                UPDATE t_outbound_messages
                                SET status = 'PENDING', error_code = NULL, error_message = NULL,
                                    payload_json = CAST(:p AS jsonb), updated_at = NOW()
                                WHERE id = :id
                                """).param("p", payload).param("id", rowId).update();
            } else {
                rowId = UUID.randomUUID();
                jdbc.sql("""
                                INSERT INTO t_outbound_messages
                                    (id, clinic_id, appointment_id, to_phone, message_type,
                                     idempotency_key, payload_json)
                                VALUES (:id, :c, CAST(:a AS uuid), :to, :t, :k, CAST(:p AS jsonb))
                                """)
                        .param("id", rowId).param("c", clinic.id())
                        .param("a", msg.appointmentId() == null ? null : msg.appointmentId().toString())
                        .param("to", toPhone).param("t", msg.messageType()).param("k", key)
                        .param("p", payload).update();
            }
            SendResult result = whatsApp.send(clinic.phoneNumberId(), payload);
            if (result.ok()) {
                messageLog.markSent(rowId, result.wamid());
                return SendOutcome.sent();
            }
            messageLog.markFailed(rowId, result.errorCode(), result.errorMessage());
            return SendOutcome.failed(result.errorCode(), result.errorMessage());
        });
        return fake;
    }

    /** Inbound dedup + recording against the real table (ON CONFLICT grammar aside). */
    private MessageLogRepository fakeMessageLog() {
        MessageLogRepository fake = mock(MessageLogRepository.class);
        when(fake.insertInbound(any(), any())).thenAnswer(invocation -> {
            UUID clinicId = invocation.getArgument(0);
            InboundMessage in = invocation.getArgument(1);
            Long existing = jdbc.sql("SELECT COUNT(*) FROM t_inbound_messages WHERE wamid = :w")
                    .param("w", in.wamid()).query(Long.class).single();
            if (existing != null && existing > 0) {
                return false;
            }
            jdbc.sql("""
                            INSERT INTO t_inbound_messages
                                (id, clinic_id, wamid, from_phone, msg_type, text_body, interactive_id)
                            VALUES (:id, :c, :w, :p, :t, :b, :i)
                            """)
                    .param("id", UUID.randomUUID()).param("c", clinicId).param("w", in.wamid())
                    .param("p", in.fromPhone()).param("t", in.msgType()).param("b", in.text())
                    .param("i", in.replyId()).update();
            return true;
        });
        return fake;
    }

    /** Session insert-if-absent + row lock, H2-grammar edition of lockOrCreate. */
    static final class TestSessionRepository extends SessionRepository {
        private final JdbcClient jdbc;

        TestSessionRepository(JdbcClient jdbc) {
            super(jdbc);
            this.jdbc = jdbc;
        }

        @Override
        public ChatSession lockOrCreate(UUID clinicId, String phone) {
            jdbc.sql("""
                            INSERT INTO t_chat_sessions (id, clinic_id, patient_phone)
                            SELECT :id, :c, :p
                            WHERE NOT EXISTS (SELECT 1 FROM t_chat_sessions
                                              WHERE clinic_id = :c AND patient_phone = :p)
                            """)
                    .param("id", UUID.randomUUID()).param("c", clinicId).param("p", phone)
                    .update();
            return jdbc.sql("""
                            SELECT id, state, CAST(context_json AS text) AS ctx, updated_at
                            FROM t_chat_sessions
                            WHERE clinic_id = :c AND patient_phone = :p
                            FOR UPDATE
                            """)
                    .param("c", clinicId).param("p", phone)
                    .query((rs, i) -> new ChatSession(
                            rs.getObject("id", UUID.class),
                            rs.getString("state"),
                            rs.getString("ctx"),
                            rs.getObject("updated_at", java.time.OffsetDateTime.class)))
                    .single();
        }
    }

    // ------------------------------------------------------------ schema (mirrors V2/V3/V12/V13)

    private void createSchema() {
        jdbc.sql("""
                        CREATE TABLE t_clinic_master (
                            id UUID PRIMARY KEY, name VARCHAR(150) NOT NULL,
                            wa_phone_number_id VARCHAR(64) NOT NULL UNIQUE,
                            wa_display_phone VARCHAR(20) NOT NULL,
                            timezone VARCHAR(50) NOT NULL DEFAULT 'Asia/Kolkata',
                            slot_duration_mins INT NOT NULL DEFAULT 15,
                            is_active BOOLEAN NOT NULL DEFAULT TRUE,
                            handoff_escalation_minutes INT NOT NULL DEFAULT 15,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_patient_master (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL, phone_e164 VARCHAR(20) NOT NULL,
                            full_name VARCHAR(150), opted_out BOOLEAN NOT NULL DEFAULT FALSE,
                            CONSTRAINT uq_patient_clinic_phone UNIQUE (clinic_id, phone_e164))
                        """).update();
        jdbc.sql("CREATE TABLE t_appointment_master (id UUID PRIMARY KEY)").update();
        jdbc.sql("""
                        CREATE TABLE t_chat_sessions (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL, patient_phone VARCHAR(20) NOT NULL,
                            state VARCHAR(30) NOT NULL DEFAULT 'IDLE', context_json JSONB NOT NULL DEFAULT '{}',
                            last_inbound_at TIMESTAMP WITH TIME ZONE,
                            version BIGINT NOT NULL DEFAULT 0,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            CONSTRAINT uq_chat_session UNIQUE (clinic_id, patient_phone))
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_inbound_messages (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                            wamid VARCHAR(128) NOT NULL UNIQUE, from_phone VARCHAR(20) NOT NULL,
                            msg_type VARCHAR(30) NOT NULL, text_body TEXT, interactive_id VARCHAR(100),
                            received_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_outbound_messages (
                            id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, clinic_id UUID NOT NULL,
                            appointment_id UUID, to_phone VARCHAR(20) NOT NULL,
                            message_type VARCHAR(30) NOT NULL, idempotency_key VARCHAR(160),
                            wamid VARCHAR(128) UNIQUE, status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
                            payload_json JSONB NOT NULL, error_code VARCHAR(50), error_message TEXT,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            CONSTRAINT uq_outbound_idempotency UNIQUE (clinic_id, idempotency_key))
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_handoff_episodes (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL, patient_id UUID NOT NULL,
                            patient_phone VARCHAR(20) NOT NULL, patient_name VARCHAR(150),
                            reason VARCHAR(30) NOT NULL, last_message_summary TEXT,
                            active_appointment_id UUID, appointment_summary VARCHAR(300),
                            status VARCHAR(20) NOT NULL DEFAULT 'OPEN',
                            opened_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            last_patient_message_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            escalation_count INT NOT NULL DEFAULT 0,
                            next_escalation_at TIMESTAMP WITH TIME ZONE,
                            acknowledged_at TIMESTAMP WITH TIME ZONE, acknowledged_by VARCHAR(150),
                            closed_at TIMESTAMP WITH TIME ZONE, close_reason VARCHAR(50),
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_handoff_staff_actions (
                            id UUID PRIMARY KEY, seq BIGINT GENERATED ALWAYS AS IDENTITY,
                            clinic_id UUID NOT NULL, session_id UUID NOT NULL,
                            episode_id UUID, patient_phone VARCHAR(20) NOT NULL,
                            action VARCHAR(30) NOT NULL, actor VARCHAR(150) NOT NULL,
                            idempotency_key VARCHAR(100), outbound_idempotency_key VARCHAR(160),
                            outbound_message_id UUID, status VARCHAR(20) NOT NULL,
                            message_text TEXT, error_code VARCHAR(50), error_message TEXT,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            completed_at TIMESTAMP WITH TIME ZONE,
                            CONSTRAINT uq_handoff_staff_action_idempotency
                                UNIQUE (clinic_id, session_id, action, idempotency_key))
                        """).update();
    }
}
