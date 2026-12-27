package com.shivam.doctordesk.portal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.conversation.ConversationService;
import com.shivam.doctordesk.conversation.HandoffNotifier;
import com.shivam.doctordesk.handoff.StaffHandoffService;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Patient;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffAction;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.StaffActionKind;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalHandoffRepository.InboxStatus;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.ChatSession;
import com.shivam.doctordesk.portal.PortalHandoffService.HandoffItem;
import com.shivam.doctordesk.portal.PortalHandoffService.InboxView;
import com.shivam.doctordesk.portal.PortalHandoffService.ReplyView;
import com.shivam.doctordesk.portal.PortalHandoffService.ResolveView;
import com.shivam.doctordesk.portal.PortalHandoffService.ThreadView;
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
 * Issue #37 against H2 (PostgreSQL mode) with DDL mirroring migrations
 * V2/V3/V12/V13/V14/V18: the portal inbox lists WAITING / IN_PROGRESS /
 * RESOLVED episodes clinic-scoped with patient, last message, waiting
 * since and per-user unread; history merges inbound + outbound; reply
 * and resolve reuse the issue #26 staff service (idempotency, audit,
 * 24-hour template, session-lock races). No real send happens: the
 * Meta client is mocked and a thin fake mirrors the idempotent
 * outbound insert H2 cannot parse, as in StaffHandoffTests.
 */
class PortalHandoffServiceTests {

    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID OTHER_CLINIC_ID = UUID.randomUUID();
    private static final UUID RECEPTION_ID = UUID.randomUUID();
    private static final UUID RECEPTION2_ID = UUID.randomUUID();
    private static final String PHONE = "+919800000001";
    private static final String PHONE2 = "+919800000002";
    private static final String PHONE3 = "+919800000003";
    private static final String PHONE4 = "+919800000004";
    private static final Instant T0 = Instant.parse("2026-12-28T10:00:00Z");
    private static final Clinic CLINIC = new Clinic(CLINIC_ID, "Test Clinic", "pnid-1",
            "+918000000000", ZoneId.of("Asia/Kolkata"), 15);

    private JdbcClient jdbc;
    private HandoffRepository handoffs;
    private SessionRepository sessions;
    private MessageLogRepository messageLog;
    private WhatsAppClient whatsApp;
    private AtomicInteger sendCount;
    private PortalHandoffService portal;
    private TransactionTemplate tx;

    private final ClinicPrincipal reception = new ClinicPrincipal(RECEPTION_ID, CLINIC_ID,
            ClinicRole.RECEPTION, null, "Riya Reception", "riya@test.example");
    private final ClinicPrincipal reception2 = new ClinicPrincipal(RECEPTION2_ID, CLINIC_ID,
            ClinicRole.RECEPTION, null, "Arjun Frontdesk", "arjun@test.example");
    private final ClinicPrincipal admin = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
            ClinicRole.ADMIN, null, "Clinic Admin", null);
    private final ClinicPrincipal doctor = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
            ClinicRole.DOCTOR, UUID.randomUUID(), "Dr A", null);
    private final ClinicPrincipal otherClinic = new ClinicPrincipal(UUID.randomUUID(),
            OTHER_CLINIC_ID, ClinicRole.RECEPTION, null, "Other Reception", null);

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:portal-handoff-" + UUID.randomUUID()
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
        seedUser(RECEPTION_ID, CLINIC_ID, "Riya Reception");
        seedUser(RECEPTION2_ID, CLINIC_ID, "Arjun Frontdesk");
        seedUser(admin.userId(), CLINIC_ID, "Clinic Admin");
        seedUser(doctor.userId(), CLINIC_ID, "Dr A");
        seedUser(otherClinic.userId(), OTHER_CLINIC_ID, "Other Reception");

        handoffs = new HandoffRepository(jdbc);
        sessions = new TestSessionRepository(jdbc);
        messageLog = new MessageLogRepository(jdbc);
        whatsApp = mock(WhatsAppClient.class);
        sendCount = new AtomicInteger();
        when(whatsApp.send(anyString(), anyString())).thenAnswer(invocation ->
                new SendResult(true, "wamid-out-" + sendCount.incrementAndGet(), null, null));
        DataSourceTransactionManager transactionManager =
                new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(transactionManager);
        Clock clock = Clock.fixed(T0, ZoneId.of("UTC"));
        StaffHandoffService staff = new StaffHandoffService(handoffs, sessions, messageLog,
                fakeMessenger(), new StaffReplyTemplate(null, null), clock, transactionManager);
        ClinicRepository clinics = mock(ClinicRepository.class);
        when(clinics.findActiveById(CLINIC_ID)).thenReturn(java.util.Optional.of(CLINIC));
        when(clinics.findActiveById(OTHER_CLINIC_ID)).thenReturn(java.util.Optional.of(
                new Clinic(OTHER_CLINIC_ID, "Other Clinic", "pnid-2", "+918000000001",
                        ZoneId.of("Asia/Kolkata"), 15)));
        portal = new PortalHandoffService(new PortalHandoffRepository(jdbc), handoffs,
                sessions, clinics, staff, TestJson.support(), clock, transactionManager);
    }

    // ------------------------------------------------------------ seeding

    private void seedUser(UUID id, UUID clinicId, String name) {
        jdbc.sql("INSERT INTO t_clinic_user (id, clinic_id, name) VALUES (:id, :c, :n)")
                .param("id", id).param("c", clinicId).param("n", name).update();
    }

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
                             String status, Instant openedAt, String acknowledgedBy,
                             Instant closedAt, String closeReason) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_handoff_episodes
                            (id, clinic_id, patient_id, patient_phone, patient_name, reason,
                             last_message_summary, appointment_summary, status, opened_at,
                             last_patient_message_at, next_escalation_at,
                             acknowledged_at, acknowledged_by, closed_at, close_reason,
                             created_at, updated_at)
                        VALUES (:id, :c, :patient, :phone, 'Snapshot Name', :reason, 'summary',
                                'Dr A, 28 Dec 2026, 10:00 AM (BOOKED_EXPECTED)', :status,
                                :opened, :opened, :next, :ackAt, :ackBy, :closedAt, :closeReason,
                                :opened, :opened)
                        """)
                .param("id", id).param("c", clinicId).param("patient", patientId)
                .param("phone", phone).param("reason", reason).param("status", status)
                .param("opened", Timestamp.from(openedAt))
                .param("next", "OPEN".equals(status)
                        ? Timestamp.from(openedAt.plus(Duration.ofMinutes(15))) : null)
                .param("ackAt", acknowledgedBy == null ? null
                        : Timestamp.from(openedAt.plus(Duration.ofMinutes(2))))
                .param("ackBy", acknowledgedBy)
                .param("closedAt", closedAt == null ? null : Timestamp.from(closedAt))
                .param("closeReason", closeReason)
                .update();
        return id;
    }

    private void seedInbound(UUID clinicId, String phone, String text, Instant receivedAt) {
        seedInbound(clinicId, phone, "TEXT", text, null, receivedAt);
    }

    private void seedInbound(UUID clinicId, String phone, String type, String text,
                             String interactiveId, Instant receivedAt) {
        jdbc.sql("""
                        INSERT INTO t_inbound_messages (id, clinic_id, wamid, from_phone, msg_type, text_body, interactive_id, received_at)
                        VALUES (:id, :c, :w, :p, :t, :text, :i, :at)
                        """)
                .param("id", UUID.randomUUID()).param("c", clinicId)
                .param("w", "wamid-in-" + UUID.randomUUID()).param("p", phone)
                .param("t", type).param("text", text).param("i", interactiveId)
                .param("at", Timestamp.from(receivedAt)).update();
    }

    private void seedOutbound(UUID clinicId, String phone, String type, String status,
                              String payloadJson, Instant createdAt) {
        jdbc.sql("""
                        INSERT INTO t_outbound_messages
                            (id, clinic_id, to_phone, message_type, idempotency_key, status,
                             payload_json, created_at, updated_at)
                        VALUES (:id, :c, :p, :t, :k, :s, CAST(:payload AS jsonb), :at, :at)
                        """)
                .param("id", UUID.randomUUID()).param("c", clinicId).param("p", phone)
                .param("t", type).param("k", "seed-" + UUID.randomUUID())
                .param("s", status).param("payload", payloadJson)
                .param("at", Timestamp.from(createdAt)).update();
    }

    /** One waiting patient: patient + handoff session + OPEN episode + trigger message. */
    private UUID seedWaiting(String phone, Instant openedAt) {
        UUID patientId = seedPatient(CLINIC_ID, phone, "Test Patient");
        seedSession(CLINIC_ID, phone, "HUMAN_HANDOFF", openedAt);
        UUID episodeId = seedEpisode(CLINIC_ID, patientId, phone, "UNRECOGNISED_TEXT",
                "OPEN", openedAt, null, null, null);
        seedInbound(CLINIC_ID, phone, "what are your fees?", openedAt.minusSeconds(5));
        return episodeId;
    }

    private String sessionState(String phone) {
        return jdbc.sql("SELECT state FROM t_chat_sessions WHERE clinic_id = :c AND patient_phone = :p")
                .param("c", CLINIC_ID).param("p", phone).query(String.class).single();
    }

    private UUID sessionId(String phone) {
        return jdbc.sql("SELECT id FROM t_chat_sessions WHERE clinic_id = :c AND patient_phone = :p")
                .param("c", CLINIC_ID).param("p", phone).query(UUID.class).single();
    }

    // ------------------------------------------------------------ inbox list

    @Test
    void listMapsStatusesCountsOrderingUnreadAndWindow() {
        UUID olderWaiting = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(40)));
        seedInbound(CLINIC_ID, PHONE, "any update please?", T0.minus(Duration.ofMinutes(5)));
        // Pre-handoff context well before the episode does not count unread.
        seedInbound(CLINIC_ID, PHONE, "book appointment", T0.minus(Duration.ofHours(2)));
        UUID newerWaiting = seedWaiting(PHONE2, T0.minus(Duration.ofMinutes(10)));
        UUID patient3 = seedPatient(CLINIC_ID, PHONE3, "In Progress Patient");
        seedSession(CLINIC_ID, PHONE3, "HUMAN_HANDOFF", T0.minus(Duration.ofMinutes(30)));
        UUID inProgress = seedEpisode(CLINIC_ID, patient3, PHONE3, "RECEPTION_COMMAND",
                "ACKNOWLEDGED", T0.minus(Duration.ofMinutes(30)), "Riya Reception", null, null);
        seedInbound(CLINIC_ID, PHONE3, "reception", T0.minus(Duration.ofMinutes(30)));
        UUID patient4 = seedPatient(CLINIC_ID, PHONE4, "Resolved Patient");
        seedSession(CLINIC_ID, PHONE4, "IDLE", T0.minus(Duration.ofMinutes(20)));
        UUID resolved = seedEpisode(CLINIC_ID, patient4, PHONE4, "UNRECOGNISED_TEXT",
                "CLOSED", T0.minus(Duration.ofHours(1)), "Riya Reception",
                T0.minus(Duration.ofMinutes(20)), "RETURNED_TO_BOT");
        seedInbound(CLINIC_ID, PHONE4, "help", T0.minus(Duration.ofHours(1)));
        // Another clinic's waiting patient never appears.
        UUID otherPatient = seedPatient(OTHER_CLINIC_ID, PHONE, "Other");
        seedSession(OTHER_CLINIC_ID, PHONE, "HUMAN_HANDOFF", T0.minus(Duration.ofHours(3)));
        seedEpisode(OTHER_CLINIC_ID, otherPatient, PHONE, "EMERGENCY", "OPEN",
                T0.minus(Duration.ofHours(3)), null, null, null);

        InboxView view = portal.list(reception, null, 100);

        assertThat(view.pollAfterSeconds()).isEqualTo(5);
        assertThat(view.counts().waiting()).isEqualTo(2);
        assertThat(view.counts().inProgress()).isEqualTo(1);
        assertThat(view.counts().resolved()).isEqualTo(1);
        // Live oldest-waiting first, resolved last.
        assertThat(view.items()).extracting(HandoffItem::id)
                .containsExactly(olderWaiting, inProgress, newerWaiting, resolved);
        HandoffItem first = view.items().get(0);
        assertThat(first.status()).isEqualTo(InboxStatus.WAITING);
        assertThat(first.patient().name()).isEqualTo("Test Patient");
        assertThat(first.patientPhone()).isEqualTo(PHONE);
        assertThat(first.waitingSince()).isEqualTo(T0.minus(Duration.ofMinutes(40)));
        assertThat(first.lastMessageText()).isEqualTo("any update please?");
        assertThat(first.lastMessage().direction()).isEqualTo("INBOUND");
        // Trigger + follow-up unread; the 2-hour-old context is not.
        assertThat(first.unreadCount()).isEqualTo(2);
        assertThat(first.windowOpen()).isTrue();
        assertThat(first.templateRequired()).isFalse();
        assertThat(first.windowWarning()).isNull();
        assertThat(first.windowExpiresAt())
                .isEqualTo(T0.minus(Duration.ofMinutes(5)).plus(Duration.ofHours(24)));
        assertThat(first.assignedTo()).isNull();
        HandoffItem owned = view.items().get(1);
        assertThat(owned.status()).isEqualTo(InboxStatus.IN_PROGRESS);
        assertThat(owned.assignedTo()).isEqualTo("Riya Reception");
        HandoffItem done = view.items().get(3);
        assertThat(done.status()).isEqualTo(InboxStatus.RESOLVED);
        assertThat(done.resolvedAt()).isEqualTo(T0.minus(Duration.ofMinutes(20)));
        assertThat(done.closeReason()).isEqualTo("RETURNED_TO_BOT");

        assertThat(portal.list(reception, InboxStatus.WAITING, 100).items())
                .extracting(HandoffItem::id).containsExactly(olderWaiting, newerWaiting);
        assertThat(portal.list(reception, InboxStatus.IN_PROGRESS, 100).items())
                .extracting(HandoffItem::id).containsExactly(inProgress);
        assertThat(portal.list(reception, InboxStatus.RESOLVED, 100).items())
                .extracting(HandoffItem::id).containsExactly(resolved);
        assertThat(portal.list(reception, null, 2).items()).hasSize(2);
        // Admin sees the same inbox.
        assertThat(portal.list(admin, null, 100).items()).hasSize(4);
    }

    @Test
    void tenantIsolationRolesAndValidation() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(10)));

        // Another clinic's id is 404 everywhere, never confirmable.
        assertThat(portal.list(otherClinic, null, 100).items()).isEmpty();
        assertThatThrownBy(() -> portal.get(otherClinic, episodeId))
                .isInstanceOfSatisfying(PortalException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> portal.messages(otherClinic, episodeId, 100))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.reply(otherClinic, episodeId, "hi", "k-other"))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.resolve(otherClinic, episodeId, "k-other"))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.markRead(otherClinic, episodeId))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.get(reception, UUID.randomUUID()))
                .isInstanceOf(PortalException.class);
        verify(whatsApp, times(0)).send(anyString(), anyString());

        // DOCTOR is 403 on the whole inbox.
        assertThatThrownBy(() -> portal.list(doctor, null, 100))
                .isInstanceOfSatisfying(AuthException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> portal.get(doctor, episodeId)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> portal.messages(doctor, episodeId, 100))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> portal.reply(doctor, episodeId, "hi", "k-doc"))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> portal.resolve(doctor, episodeId, "k-doc"))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> portal.markRead(doctor, episodeId))
                .isInstanceOf(AuthException.class);

        assertThatThrownBy(() -> portal.list(null, null, 100))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.list(reception, null, 0))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.list(reception, null, 501))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.messages(reception, episodeId, 0))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.get(reception, null))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.reply(reception, episodeId, "hi", "bad key!"))
                .isInstanceOfSatisfying(PortalException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> portal.resolve(reception, episodeId, "bad key!"))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> portal.resolve(reception, episodeId, "x".repeat(101)))
                .isInstanceOf(PortalException.class);
    }

    // ------------------------------------------------------------ history / unread

    @Test
    void historyMergesInboundOutboundAndMarksReadPerUser() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(40)));
        // Bot context before handoff, interactive + media during it.
        seedOutbound(CLINIC_ID, PHONE, "INTERACTIVE", "READ",
                "{\"type\":\"interactive\",\"interactive\":{\"type\":\"button\","
                        + "\"body\":{\"text\":\"How can I help?\"}}}",
                T0.minus(Duration.ofMinutes(50)));
        seedInbound(CLINIC_ID, PHONE, "INTERACTIVE", null, "reception",
                T0.minus(Duration.ofMinutes(39)));
        seedInbound(CLINIC_ID, PHONE, "IMAGE", null, null, T0.minus(Duration.ofMinutes(38)));
        seedOutbound(CLINIC_ID, PHONE, "TEXT", "DELIVERED",
                "{\"type\":\"text\",\"text\":{\"body\":\"Connecting you to reception.\"}}",
                T0.minus(Duration.ofMinutes(37)));
        seedInbound(CLINIC_ID, PHONE, "fees please", T0.minus(Duration.ofMinutes(5)));

        assertThat(portal.get(reception, episodeId).unreadCount()).isEqualTo(4);

        ThreadView thread = portal.messages(reception, episodeId, 100);

        assertThat(thread.hasMore()).isFalse();
        assertThat(thread.windowOpen()).isTrue();
        assertThat(thread.messages()).extracting(m -> m.direction() + ":" + m.sender())
                .containsExactly("OUTBOUND:BOT", "INBOUND:PATIENT", "INBOUND:PATIENT",
                        "INBOUND:PATIENT", "OUTBOUND:BOT", "INBOUND:PATIENT");
        assertThat(thread.messages()).extracting(m -> m.text())
                .containsExactly("How can I help?", "what are your fees?",
                        "Selected: reception", "Unsupported media: IMAGE",
                        "Connecting you to reception.", "fees please");
        assertThat(thread.messages().get(2).interactiveId()).isEqualTo("reception");
        assertThat(thread.messages().get(5).status()).isEqualTo("RECEIVED");
        // Opening the thread cleared only the caller's unread.
        assertThat(thread.handoff().unreadCount()).isZero();
        assertThat(portal.get(reception, episodeId).unreadCount()).isZero();
        assertThat(portal.get(reception2, episodeId).unreadCount()).isEqualTo(4);
        // Explicit mark-read for the second user; then a new patient
        // message is exactly one unread for both.
        assertThat(portal.markRead(reception2, episodeId).unreadCount()).isZero();
        seedInbound(CLINIC_ID, PHONE, "still waiting", T0.minus(Duration.ofMinutes(1)));
        assertThat(portal.get(reception, episodeId).unreadCount()).isEqualTo(1);
        assertThat(portal.get(reception2, episodeId).unreadCount()).isEqualTo(1);
        assertThat(portal.get(reception, episodeId).lastMessageText())
                .isEqualTo("still waiting");

        // Paging: latest 2 chronological, hasMore set.
        ThreadView page = portal.messages(reception, episodeId, 2);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.messages()).extracting(m -> m.text())
                .containsExactly("fees please", "still waiting");
    }

    @Test
    void historyExtractsTemplateAndDegradesUnreadablePayloads() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(40)));
        seedOutbound(CLINIC_ID, PHONE, "TEMPLATE", "SENT",
                "{\"type\":\"template\",\"template\":{\"name\":\"handoff_staff_reply_v1\","
                        + "\"components\":[{\"type\":\"body\",\"parameters\":["
                        + "{\"type\":\"text\",\"text\":\"Test Clinic\"},"
                        + "{\"type\":\"text\",\"text\":\"We are open till 9 PM.\"}]}]}}",
                T0.minus(Duration.ofMinutes(30)));
        seedOutbound(CLINIC_ID, PHONE, "TEMPLATE", "SENT",
                "{\"type\":\"template\",\"template\":{\"name\":\"appointment_reminder_v1\","
                        + "\"components\":[{\"type\":\"body\",\"parameters\":["
                        + "{\"type\":\"text\",\"text\":\"Dr A\"},"
                        + "{\"type\":\"text\",\"text\":\"tomorrow 10 AM\"}]}]}}",
                T0.minus(Duration.ofMinutes(29)));
        seedOutbound(CLINIC_ID, PHONE, "TEMPLATE", "SENT",
                "{\"type\":\"template\",\"template\":{\"name\":\"bare_template_v1\"}}",
                T0.minus(Duration.ofMinutes(28)));
        seedOutbound(CLINIC_ID, PHONE, "TEXT", "FAILED", "{\"unexpected\":true}",
                T0.minus(Duration.ofMinutes(27)));

        ThreadView thread = portal.messages(reception, episodeId, 100);

        assertThat(thread.messages()).extracting(m -> m.text())
                .contains("We are open till 9 PM.", "Dr A tomorrow 10 AM",
                        "[template: bare_template_v1]", "[text message]");
        // Latest message preview is the outbound one.
        assertThat(portal.get(reception, episodeId).lastMessage().direction())
                .isEqualTo("OUTBOUND");
    }

    // ------------------------------------------------------------ reply

    @Test
    void replyMarksInProgressWithStaffIdentityAndIsIdempotent() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));

        ReplyView result = portal.reply(reception, episodeId,
                "Hello, the consultation fee is Rs 500.", "reply-1");
        ReplyView replay = portal.reply(reception, episodeId,
                "Hello, the consultation fee is Rs 500.", "reply-1");

        assertThat(result.replayed()).isFalse();
        assertThat(result.deliveryStatus()).isEqualTo("SENT");
        assertThat(result.messageKind()).isEqualTo("TEXT");
        assertThat(result.windowOpen()).isTrue();
        assertThat(result.templateRequired()).isFalse();
        assertThat(result.actor()).isEqualTo("Riya Reception");
        assertThat(result.idempotencyKey()).isEqualTo("reply-1");
        assertThat(result.handoff().status()).isEqualTo(InboxStatus.IN_PROGRESS);
        assertThat(result.handoff().assignedTo()).isEqualTo("Riya Reception");
        assertThat(result.handoff().unreadCount()).isZero();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.auditId()).isEqualTo(result.auditId());
        verify(whatsApp, times(1)).send(eq("pnid-1"), anyString());

        // Audit: implicit takeover + reply, both with the JWT identity.
        List<StaffAction> audit = handoffs.staffActionsForSession(CLINIC_ID, sessionId(PHONE));
        assertThat(audit).extracting(StaffAction::action)
                .containsExactly(StaffActionKind.TAKEOVER, StaffActionKind.STAFF_REPLY);
        assertThat(audit).allSatisfy(a -> assertThat(a.actor()).isEqualTo("Riya Reception"));

        // History attributes the staff message with the exact text.
        ThreadView thread = portal.messages(reception2, episodeId, 100);
        assertThat(thread.messages())
                .filteredOn(m -> "STAFF".equals(m.sender()))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.actor()).isEqualTo("Riya Reception");
                    assertThat(m.text()).isEqualTo("Hello, the consultation fee is Rs 500.");
                    assertThat(m.status()).isEqualTo("SENT");
                });

        // Same key, different text: 409, never a second send.
        assertThatThrownBy(() -> portal.reply(reception, episodeId, "different", "reply-1"))
                .isInstanceOfSatisfying(PortalException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
        verify(whatsApp, times(1)).send(anyString(), anyString());

        // A different staff member replying takes over ownership.
        ReplyView handover = portal.reply(reception2, episodeId, "Taking this over.",
                "reply-2");
        assertThat(handover.handoff().assignedTo()).isEqualTo("Arjun Frontdesk");
        assertThat(portal.get(reception, episodeId).status())
                .isEqualTo(InboxStatus.IN_PROGRESS);
    }

    @Test
    void replyOutsideWindowWarnsAndUsesTemplate() {
        UUID patientId = seedPatient(CLINIC_ID, PHONE, "Test Patient");
        seedSession(CLINIC_ID, PHONE, "HUMAN_HANDOFF", T0.minus(Duration.ofHours(30)));
        UUID episodeId = seedEpisode(CLINIC_ID, patientId, PHONE, "RECEPTION_COMMAND",
                "OPEN", T0.minus(Duration.ofHours(30)), null, null, null);
        seedInbound(CLINIC_ID, PHONE, "reception", T0.minus(Duration.ofHours(30)));

        HandoffItem item = portal.get(reception, episodeId);
        assertThat(item.windowOpen()).isFalse();
        assertThat(item.templateRequired()).isTrue();
        assertThat(item.windowWarning()).contains("24-hour WhatsApp window closed")
                .contains("template");
        assertThat(item.windowExpiresAt())
                .isEqualTo(T0.minus(Duration.ofHours(30)).plus(Duration.ofHours(24)));

        ReplyView result = portal.reply(reception, episodeId,
                "Sorry for the delay.\nWe are open till 9 PM.", "reply-old");

        assertThat(result.messageKind()).isEqualTo("TEMPLATE");
        assertThat(result.windowOpen()).isFalse();
        assertThat(result.templateRequired()).isTrue();
        assertThat(result.windowWarning()).contains("template");
        assertThat(result.handoff().status()).isEqualTo(InboxStatus.IN_PROGRESS);
        String payload = jdbc.sql("SELECT CAST(payload_json AS text) FROM t_outbound_messages")
                .query(String.class).single();
        assertThat(payload).contains("handoff_staff_reply_v1")
                .contains("Sorry for the delay. We are open till 9 PM.");
    }

    @Test
    void failedReplyIsRecordedAndRetryableWithSameKey() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        when(whatsApp.send(anyString(), anyString()))
                .thenReturn(new SendResult(false, null, "131047", "Re-engagement message"))
                .thenReturn(new SendResult(true, "wamid-retry", null, null));

        ReplyView failed = portal.reply(reception, episodeId, "Hello", "reply-fail");
        ReplyView retried = portal.reply(reception, episodeId, "Hello", "reply-fail");

        assertThat(failed.deliveryStatus()).isEqualTo("FAILED");
        assertThat(failed.handoff().status()).isEqualTo(InboxStatus.IN_PROGRESS);
        assertThat(retried.deliveryStatus()).isEqualTo("SENT");
        assertThat(retried.wamid()).isEqualTo("wamid-retry");
        assertThat(retried.auditId()).isEqualTo(failed.auditId());
        Long outboundRows = jdbc.sql("SELECT COUNT(*) FROM t_outbound_messages")
                .query(Long.class).single();
        assertThat(outboundRows).isEqualTo(1L);
    }

    @Test
    void replyConflictsForResolvedAlertOnlySupersededAndMissingSession() {
        // Alert-only emergency episode: session never entered handoff.
        UUID patientId = seedPatient(CLINIC_ID, PHONE, "Emergency Patient");
        seedSession(CLINIC_ID, PHONE, "IDLE", T0);
        UUID emergency = seedEpisode(CLINIC_ID, patientId, PHONE, "EMERGENCY", "OPEN",
                T0.minus(Duration.ofMinutes(5)), null, null, null);
        seedInbound(CLINIC_ID, PHONE, "chest pain", T0.minus(Duration.ofMinutes(5)));
        assertThatThrownBy(() -> portal.reply(reception, emergency, "hi", "k-emg"))
                .isInstanceOfSatisfying(PortalException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));

        // Superseded acknowledged episode while a newer handoff is live.
        UUID patient2 = seedPatient(CLINIC_ID, PHONE2, "Test Patient");
        seedSession(CLINIC_ID, PHONE2, "HUMAN_HANDOFF", T0.minus(Duration.ofMinutes(10)));
        UUID old = seedEpisode(CLINIC_ID, patient2, PHONE2, "EMERGENCY", "ACKNOWLEDGED",
                T0.minus(Duration.ofHours(2)), "Riya Reception", null, null);
        UUID current = seedEpisode(CLINIC_ID, patient2, PHONE2, "UNRECOGNISED_TEXT", "OPEN",
                T0.minus(Duration.ofMinutes(10)), null, null, null);
        seedInbound(CLINIC_ID, PHONE2, "help", T0.minus(Duration.ofMinutes(10)));
        assertThatThrownBy(() -> portal.reply(reception, old, "hi", "k-old"))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("newer handoff");
        // Replying on the current item works; its key cannot be reused
        // on a later handoff for the same patient.
        portal.reply(reception, current, "hello", "k-current");
        portal.resolve(reception, current, "resolve-current");
        UUID next = seedEpisode(CLINIC_ID, patient2, PHONE2, "UNRECOGNISED_TEXT", "OPEN",
                T0, null, null, null);
        jdbc.sql("UPDATE t_chat_sessions SET state = 'HUMAN_HANDOFF' WHERE patient_phone = :p")
                .param("p", PHONE2).update();
        assertThatThrownBy(() -> portal.reply(reception, next, "hello", "k-current"))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("different handoff");
        assertThatThrownBy(() -> portal.resolve(reception, next, "resolve-current"))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("different handoff");

        // Resolved item: fresh reply 409, replay of the sent key returns it.
        UUID episodeId = seedWaiting(PHONE3, T0.minus(Duration.ofMinutes(15)));
        portal.reply(reception, episodeId, "done soon", "k-done");
        portal.resolve(reception, episodeId, "k-resolve-done");
        assertThatThrownBy(() -> portal.reply(reception, episodeId, "again", "k-again"))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("already resolved");
        ReplyView replay = portal.reply(reception, episodeId, "done soon", "k-done");
        assertThat(replay.replayed()).isTrue();

        // Episode whose session row is gone cannot be actioned.
        UUID patient4 = seedPatient(CLINIC_ID, PHONE4, "No Session");
        UUID orphan = seedEpisode(CLINIC_ID, patient4, PHONE4, "EMERGENCY", "OPEN",
                T0, null, null, null);
        assertThatThrownBy(() -> portal.reply(reception, orphan, "hi", "k-orphan"))
                .isInstanceOf(PortalException.class)
                .hasMessageContaining("session no longer exists");
        assertThatThrownBy(() -> portal.resolve(reception, orphan, "k-orphan"))
                .isInstanceOf(PortalException.class);
    }

    @Test
    void actorFallsBackToEmailThenUserId() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(10)));
        ClinicPrincipal emailOnly = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
                ClinicRole.RECEPTION, null, " ", "desk@test.example");
        seedUser(emailOnly.userId(), CLINIC_ID, "Desk");
        assertThat(portal.reply(emailOnly, episodeId, "hi", "k-email").actor())
                .isEqualTo("desk@test.example");

        UUID episode2 = seedWaiting(PHONE2, T0.minus(Duration.ofMinutes(10)));
        ClinicPrincipal idOnly = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
                ClinicRole.ADMIN, null, null, null);
        seedUser(idOnly.userId(), CLINIC_ID, "Id Only");
        assertThat(portal.reply(idOnly, episode2, "hi", "k-id").actor())
                .isEqualTo(idOnly.userId().toString());
    }

    // ------------------------------------------------------------ resolve

    @Test
    void resolveReturnsPatientToBotWithAuditAndReplay() {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        portal.reply(reception, episodeId, "Fee is Rs 500.", "reply-1");

        ResolveView result = portal.resolve(reception, episodeId, "resolve-1");
        ResolveView replay = portal.resolve(reception, episodeId, "resolve-1");

        assertThat(result.replayed()).isFalse();
        assertThat(result.returnedToBot()).isTrue();
        assertThat(result.sessionState()).isEqualTo("IDLE");
        assertThat(result.deliveryStatus()).isEqualTo("SENT");
        assertThat(result.actor()).isEqualTo("Riya Reception");
        assertThat(result.handoff().status()).isEqualTo(InboxStatus.RESOLVED);
        assertThat(result.handoff().closeReason()).isEqualTo("RETURNED_TO_BOT");
        assertThat(result.handoff().resolvedAt()).isEqualTo(T0);
        assertThat(sessionState(PHONE)).isEqualTo("IDLE");
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.auditId()).isEqualTo(result.auditId());
        // Reply + exactly one return notice.
        verify(whatsApp, times(2)).send(anyString(), anyString());
        String payload = jdbc.sql("""
                        SELECT CAST(payload_json AS text) FROM t_outbound_messages
                        WHERE idempotency_key LIKE 'return-to-bot:%'
                        """).query(String.class).single();
        assertThat(payload).contains("You're back with the booking assistant");

        List<StaffAction> audit = handoffs.staffActionsForSession(CLINIC_ID, sessionId(PHONE));
        assertThat(audit).extracting(StaffAction::action).containsExactly(
                StaffActionKind.TAKEOVER, StaffActionKind.STAFF_REPLY,
                StaffActionKind.RETURN_TO_BOT);
        assertThat(portal.list(reception, InboxStatus.WAITING, 100).items()).isEmpty();
        assertThat(portal.list(reception, null, 100).counts().resolved()).isEqualTo(1);

        // Second resolve with a different key is a conflict, no notice.
        assertThatThrownBy(() -> portal.resolve(reception2, episodeId, "resolve-2"))
                .isInstanceOfSatisfying(PortalException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
        verify(whatsApp, times(2)).send(anyString(), anyString());
    }

    @Test
    void resolveAlertOnlyAndSupersededEpisodesClearsQueueWithoutNotice() {
        // Emergency alert, bot still talking to the patient.
        UUID patientId = seedPatient(CLINIC_ID, PHONE, "Emergency Patient");
        seedSession(CLINIC_ID, PHONE, "IDLE", T0);
        UUID emergency = seedEpisode(CLINIC_ID, patientId, PHONE, "EMERGENCY", "OPEN",
                T0.minus(Duration.ofMinutes(5)), null, null, null);
        seedInbound(CLINIC_ID, PHONE, "chest pain", T0.minus(Duration.ofMinutes(5)));

        ResolveView result = portal.resolve(reception, emergency, "resolve-emg");
        ResolveView replay = portal.resolve(reception, emergency, "resolve-emg");

        assertThat(result.returnedToBot()).isFalse();
        assertThat(result.deliveryStatus()).isNull();
        assertThat(result.sessionState()).isEqualTo("IDLE");
        assertThat(result.handoff().status()).isEqualTo(InboxStatus.RESOLVED);
        assertThat(result.handoff().closeReason()).isEqualTo("RESOLVED_FROM_PORTAL");
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.auditId()).isEqualTo(result.auditId());
        verify(whatsApp, times(0)).send(anyString(), anyString());
        List<StaffAction> audit = handoffs.staffActionsForSession(CLINIC_ID, sessionId(PHONE));
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).action()).isEqualTo(StaffActionKind.RETURN_TO_BOT);
        assertThat(audit.get(0).actor()).isEqualTo("Riya Reception");
        assertThatThrownBy(() -> portal.resolve(reception, emergency, "resolve-emg-2"))
                .isInstanceOf(PortalException.class);

        // Superseded acknowledged episode: closing it leaves the live
        // handoff (and the patient with staff) untouched.
        UUID patient2 = seedPatient(CLINIC_ID, PHONE2, "Test Patient");
        seedSession(CLINIC_ID, PHONE2, "HUMAN_HANDOFF", T0.minus(Duration.ofMinutes(10)));
        UUID old = seedEpisode(CLINIC_ID, patient2, PHONE2, "EMERGENCY", "ACKNOWLEDGED",
                T0.minus(Duration.ofHours(2)), "Riya Reception", null, null);
        UUID current = seedEpisode(CLINIC_ID, patient2, PHONE2, "UNRECOGNISED_TEXT", "OPEN",
                T0.minus(Duration.ofMinutes(10)), null, null, null);
        seedInbound(CLINIC_ID, PHONE2, "help", T0.minus(Duration.ofMinutes(10)));

        ResolveView closedOld = portal.resolve(reception, old, "resolve-old");
        assertThat(closedOld.returnedToBot()).isFalse();
        assertThat(closedOld.handoff().status()).isEqualTo(InboxStatus.RESOLVED);
        assertThat(sessionState(PHONE2)).isEqualTo("HUMAN_HANDOFF");
        assertThat(portal.get(reception, current).status()).isEqualTo(InboxStatus.WAITING);
        verify(whatsApp, times(0)).send(anyString(), anyString());

        // The live item then resolves normally back to the bot.
        ResolveView closedCurrent = portal.resolve(reception, current, "resolve-current");
        assertThat(closedCurrent.returnedToBot()).isTrue();
        assertThat(sessionState(PHONE2)).isEqualTo("IDLE");
    }

    // ------------------------------------------------------------ races

    @Test
    void resolveRacingPatientMessageLosesNothingAndSendsOneNotice() throws Exception {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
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
            // Patient message first: holds the session lock inside its
            // transaction, bot silent during handoff.
            Future<List<OutMsg>> patient = executor.submit(() -> tx.execute(status ->
                    racing.handle(CLINIC, new InboundMessage("wamid-race-1", PHONE,
                            Kind.TEXT, "anyone there?", null, "TEXT"))));
            assertThat(patientInsideTx.await(10, TimeUnit.SECONDS)).isTrue();
            // Portal resolve must wait for the lock, not race past it.
            Future<ResolveView> resolved = executor.submit(() ->
                    portal.resolve(reception, episodeId, "resolve-race"));
            Thread.sleep(400);
            assertThat(resolved.isDone()).isFalse();
            releasePatient.countDown();

            assertThat(patient.get(15, TimeUnit.SECONDS)).isEmpty();
            ResolveView result = resolved.get(15, TimeUnit.SECONDS);
            assertThat(result.handoff().status()).isEqualTo(InboxStatus.RESOLVED);
            assertThat(result.deliveryStatus()).isEqualTo("SENT");
        } finally {
            executor.shutdownNow();
        }
        // Message recorded and visible in history, one notice, bot back.
        ThreadView thread = portal.messages(reception, episodeId, 100);
        assertThat(thread.messages()).extracting(m -> m.text()).contains("anyone there?");
        verify(whatsApp, times(1)).send(anyString(), anyString());
        assertThat(sessionState(PHONE)).isEqualTo("IDLE");
    }

    @Test
    void doubleResolveRaceSendsExactlyOneNotice() throws Exception {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Object> first = executor.submit(() -> resolveOutcome(episodeId, "race-a"));
            Future<Object> second = executor.submit(() -> resolveOutcome(episodeId, "race-b"));
            List<Object> outcomes = List.of(first.get(15, TimeUnit.SECONDS),
                    second.get(15, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(o -> o instanceof ResolveView)).hasSize(1);
            assertThat(outcomes.stream().filter(o -> o instanceof PortalException)).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
        verify(whatsApp, times(1)).send(anyString(), anyString());
        assertThat(sessionState(PHONE)).isEqualTo("IDLE");
        assertThat(handoffs.staffActionsForSession(CLINIC_ID, sessionId(PHONE)))
                .filteredOn(a -> a.action() == StaffActionKind.RETURN_TO_BOT)
                .hasSize(1);
    }

    @Test
    void replyRacingResolveNeverDoubleSendsOrLosesResolve() throws Exception {
        UUID episodeId = seedWaiting(PHONE, T0.minus(Duration.ofMinutes(20)));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Object> reply = executor.submit(() -> {
                try {
                    return portal.reply(reception, episodeId, "On it.", "race-reply");
                } catch (PortalException e) {
                    return e;
                }
            });
            Future<Object> resolve = executor.submit(() ->
                    resolveOutcome(episodeId, "race-resolve"));
            Object replyOutcome = reply.get(15, TimeUnit.SECONDS);
            Object resolveOutcome = resolve.get(15, TimeUnit.SECONDS);
            // Resolve always lands; reply either landed first or 409s.
            assertThat(resolveOutcome).isInstanceOf(ResolveView.class);
            assertThat(replyOutcome).isInstanceOfAny(ReplyView.class, PortalException.class);
        } finally {
            executor.shutdownNow();
        }
        assertThat(sessionState(PHONE)).isEqualTo("IDLE");
        assertThat(portal.get(reception, episodeId).status()).isEqualTo(InboxStatus.RESOLVED);
        // Exactly one return notice; at most one staff reply.
        assertThat(handoffs.staffActionsForSession(CLINIC_ID, sessionId(PHONE)))
                .filteredOn(a -> a.action() == StaffActionKind.RETURN_TO_BOT)
                .hasSize(1);
        assertThat(handoffs.staffActionsForSession(CLINIC_ID, sessionId(PHONE)))
                .filteredOn(a -> a.action() == StaffActionKind.STAFF_REPLY)
                .hasSizeLessThanOrEqualTo(1);
    }

    private Object resolveOutcome(UUID episodeId, String key) {
        try {
            return portal.resolve(reception, episodeId, key);
        } catch (PortalException e) {
            return e;
        }
    }

    // ------------------------------------------------------------ conversation helper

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

    // ------------------------------------------------------------ H2-grammar fakes

    /**
     * Mirrors OutboundMessenger + insertOutboundPending against the real
     * outbound table, as in StaffHandoffTests (ON CONFLICT ... RETURNING
     * does not parse on H2).
     */
    private OutboundMessenger fakeMessenger() {
        OutboundMessenger fake = mock(OutboundMessenger.class);
        when(fake.send(any(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            Clinic clinic = invocation.getArgument(0);
            String toPhone = invocation.getArgument(1);
            String key = invocation.getArgument(2);
            OutMsg msg = invocation.getArgument(3);
            Map<String, Object> body = new java.util.LinkedHashMap<>(msg.content());
            body.put("messaging_product", "whatsapp");
            body.put("to", toPhone);
            String payload = TestJson.support().toJson(body);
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

    // ------------------------------------------------------------ schema (mirrors V2/V3/V12/V13/V14/V18)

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
                        CREATE TABLE t_clinic_user (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL, name VARCHAR(150) NOT NULL)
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
        jdbc.sql("""
                        CREATE TABLE t_handoff_read_markers (
                            episode_id UUID NOT NULL, clinic_id UUID NOT NULL,
                            user_id UUID NOT NULL,
                            last_read_at TIMESTAMP WITH TIME ZONE NOT NULL,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            CONSTRAINT pk_handoff_read_marker PRIMARY KEY (episode_id, user_id))
                        """).update();
    }
}
