package com.shivam.doctordesk.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.conversation.ConversationService;
import com.shivam.doctordesk.conversation.HandoffNotifier;
import com.shivam.doctordesk.conversation.HandoffNotifier.HandoffRequest;
import com.shivam.doctordesk.conversation.State;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Patient;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Episode;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.EpisodeStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationKind;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Notification;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.NotificationStatus;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.ChatSession;
import com.shivam.doctordesk.support.TestJson;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;
import com.shivam.doctordesk.whatsapp.outbound.HandoffAlertTemplate;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger.SendOutcome;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #25 against H2 (PostgreSQL mode) with DDL mirroring migration V12:
 * entering handoff opens exactly one episode and alerts every configured
 * staff number once, repeat messages never re-notify, send failures are
 * recorded (and never break the patient flow), unacknowledged episodes
 * escalate after the clinic's delay, acknowledgement/closing stops
 * escalation, and logs only ever carry masked phones. The WhatsApp sender
 * is mocked — no real send happens in tests.
 */
class HandoffNotificationTests {

    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID PATIENT_ID = UUID.randomUUID();
    private static final String PATIENT_PHONE = "+919800000001";
    private static final String STAFF_PHONE = "+919800000099";
    private static final String STAFF2_PHONE = "+919800000098";
    private static final Instant T0 = Instant.parse("2026-12-27T10:00:00Z");
    private static final Clinic CLINIC = new Clinic(CLINIC_ID, "Test Clinic", "pnid-1",
            "+918000000000", ZoneId.of("Asia/Kolkata"), 15);

    /** Mutable clock so escalation/retry timing is asserted, not slept through. */
    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(T0);

        void advance(Duration duration) {
            now.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private JdbcClient jdbc;
    private HandoffRepository handoffs;
    private OutboundMessenger messenger;
    private MutableClock clock;
    private HandoffNotificationService service;
    private HandoffNotifier notifier;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:handoff-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        jdbc.sql("""
                        INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins)
                        VALUES (:id, 'Test Clinic', 'pnid-1', '+918000000000', 'Asia/Kolkata', 15)
                        """).param("id", CLINIC_ID).update();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, full_name) VALUES (:id, :c, :p, 'Test Patient')")
                .param("id", PATIENT_ID).param("c", CLINIC_ID).param("p", PATIENT_PHONE).update();

        handoffs = new HandoffRepository(jdbc);
        messenger = mock(OutboundMessenger.class);
        when(messenger.sendToStaff(any(), anyString(), anyString(), any())).thenReturn(SendOutcome.sent());
        clock = new MutableClock();
        service = new HandoffNotificationService(handoffs, new ClinicRepository(jdbc), messenger,
                new HandoffAlertTemplate(null, null),
                new HandoffNotificationProperties(true, 20, 2, 60, 900, 300), clock);
        notifier = new HandoffNotifier(handoffs, service, clock, Runnable::run);
    }

    private HandoffRequest request(Reason reason, String summary) {
        return new HandoffRequest(CLINIC, PATIENT_ID, PATIENT_PHONE, "Test Patient", reason,
                summary, null, "Dr A, 28 Dec 2026, 10:00 AM - 11:00 AM (BOOKED_EXPECTED)");
    }

    private List<OutMsg> sentMessages(int expectedSends) {
        ArgumentCaptor<OutMsg> captor = ArgumentCaptor.forClass(OutMsg.class);
        verify(messenger, times(expectedSends)).sendToStaff(any(), anyString(), anyString(), captor.capture());
        return captor.getAllValues();
    }

    @SuppressWarnings("unchecked")
    private static List<String> templateParams(OutMsg msg) {
        Map<String, Object> template = (Map<String, Object>) msg.content().get("template");
        List<Map<String, Object>> components = (List<Map<String, Object>>) template.get("components");
        List<Map<String, Object>> parameters =
                (List<Map<String, Object>>) components.get(0).get("parameters");
        return parameters.stream().map(p -> (String) p.get("text")).toList();
    }

    @Test
    void handoffAlertsEveryStaffContactExactlyOnceWithFullContext() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        service.addContact(CLINIC_ID, "Clinic manager", STAFF2_PHONE);

        Optional<UUID> episodeId = notifier.requested(request(Reason.UNRECOGNISED_TEXT, "what are your fees?"));

        assertThat(episodeId).isPresent();
        Episode episode = handoffs.findEpisode(CLINIC_ID, episodeId.get()).orElseThrow();
        assertThat(episode.status()).isEqualTo(EpisodeStatus.OPEN);
        assertThat(episode.nextEscalationAt()).isEqualTo(T0.plus(Duration.ofMinutes(15)));
        List<Notification> notifications = handoffs.notificationsForEpisode(episodeId.get());
        assertThat(notifications).hasSize(2)
                .allSatisfy(n -> {
                    assertThat(n.kind()).isEqualTo(NotificationKind.INITIAL);
                    assertThat(n.status()).isEqualTo(NotificationStatus.SENT);
                    assertThat(n.attempts()).isEqualTo(1);
                    assertThat(n.sentAt()).isEqualTo(T0);
                    assertThat(n.idempotencyKey()).startsWith("handoff:" + episodeId.get() + ":initial:0:");
                });
        // Outside the staff 24h window the approved template carries the
        // full context: clinic, patient name + full phone, reason, last
        // message, clinic-local timestamp, active appointment.
        for (OutMsg msg : sentMessages(2)) {
            assertThat(msg.messageType()).isEqualTo("TEMPLATE");
            assertThat(templateParams(msg)).containsExactly(
                    "Test Clinic", "Test Patient", PATIENT_PHONE, "Unrecognised message",
                    "what are your fees?", "27 Dec 2026, 3:30 PM",
                    "Dr A, 28 Dec 2026, 10:00 AM - 11:00 AM (BOOKED_EXPECTED)");
        }

        // Repeat handoff requests / patient messages during the same
        // episode never re-notify staff.
        assertThat(notifier.requested(request(Reason.UNRECOGNISED_TEXT, "hello? anyone there?")))
                .contains(episodeId.get());
        notifier.patientMessagedDuringHandoff(CLINIC, PATIENT_PHONE);
        service.dispatchDue();
        assertThat(handoffs.notificationsForEpisode(episodeId.get())).hasSize(2);
        verify(messenger, times(2)).sendToStaff(any(), anyString(), anyString(), any());
    }

    @Test
    void staffInside24HourWindowGetsFreeFormText() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        jdbc.sql("""
                        INSERT INTO t_inbound_messages (id, clinic_id, wamid, from_phone, msg_type, received_at)
                        VALUES (:id, :c, 'wamid-staff-1', :p, 'TEXT', :at)
                        """)
                .param("id", UUID.randomUUID()).param("c", CLINIC_ID).param("p", STAFF_PHONE)
                .param("at", java.sql.Timestamp.from(T0.minus(Duration.ofHours(2)))).update();

        notifier.requested(request(Reason.RECEPTION_COMMAND, "Tapped the Reception option"));
        OutMsg msg = sentMessages(1).get(0);
        assertThat(msg.messageType()).isEqualTo("TEXT");
        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) msg.content().get("text");
        assertThat((String) text.get("body"))
                .contains("Patient needs reception — Test Clinic")
                .contains("Patient: Test Patient")
                .contains("Phone: " + PATIENT_PHONE)
                .contains("Reason: Patient asked for reception")
                .contains("Last message: Tapped the Reception option")
                .contains("Time: 27 Dec 2026, 3:30 PM")
                .contains("Appointment: Dr A, 28 Dec 2026");
    }

    @Test
    void sendFailureIsRecordedRetriedAndTerminallyFailed() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        when(messenger.sendToStaff(any(), anyString(), anyString(), any()))
                .thenReturn(SendOutcome.failed("131047", "Re-engagement message"));

        UUID episodeId = notifier.requested(request(Reason.UNSUPPORTED_MEDIA, "Unsupported media: IMAGE"))
                .orElseThrow();

        Notification first = handoffs.notificationsForEpisode(episodeId).get(0);
        assertThat(first.status()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(first.attempts()).isEqualTo(1);
        assertThat(first.lastErrorCode()).isEqualTo("131047");
        assertThat(first.nextAttemptAt()).isEqualTo(T0.plusSeconds(60));

        // Not due yet: no retry before the backoff elapses.
        service.dispatchDue();
        verify(messenger, times(1)).sendToStaff(any(), anyString(), anyString(), any());

        clock.advance(Duration.ofSeconds(61));
        service.dispatchDue();
        Notification terminal = handoffs.notificationsForEpisode(episodeId).get(0);
        assertThat(terminal.status()).isEqualTo(NotificationStatus.FAILED);
        assertThat(terminal.attempts()).isEqualTo(2);
        assertThat(handoffs.findFailed(CLINIC_ID, 10)).extracting(Notification::id)
                .containsExactly(terminal.id());
    }

    @Test
    void notificationFailureDoesNotBreakPatientFlow() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        when(messenger.sendToStaff(any(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("meta unreachable"));

        ClinicRepository clinics = mock(ClinicRepository.class);
        BookingRepository booking = mock(BookingRepository.class);
        SessionRepository sessions = mock(SessionRepository.class);
        MessageLogRepository messageLog = mock(MessageLogRepository.class);
        when(messageLog.insertInbound(eq(CLINIC_ID), any())).thenReturn(true);
        when(booking.resolvePatient(eq(CLINIC_ID), eq(PATIENT_PHONE), any()))
                .thenReturn(new Patient(PATIENT_ID, "Test Patient", "PATIENT_CONFIRMED"));
        when(booking.upcomingForPatient(eq(CLINIC_ID), eq(PATIENT_ID), any())).thenReturn(List.of());
        UUID sessionId = UUID.randomUUID();
        when(sessions.lockOrCreate(CLINIC_ID, PATIENT_PHONE)).thenReturn(
                new ChatSession(sessionId, State.IDLE.name(), "{}", OffsetDateTime.now()));
        ConversationService conversation = new ConversationService(clinics, booking, sessions,
                messageLog, mock(BookingService.class), notifier,
                mock(com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.class),
                TestJson.support());

        List<OutMsg> out = conversation.handle(CLINIC, new InboundMessage(
                "wamid-1", PATIENT_PHONE, Kind.TEXT, "what are your fees?", null, "TEXT"));

        // Patient still gets the handoff reply and the session hands off;
        // the staff-send failure is recorded for retry, not thrown.
        assertThat(out).hasSize(1);
        verify(sessions).save(eq(sessionId), eq(State.HUMAN_HANDOFF.name()), anyString());
        Episode episode = handoffs.findOpenEpisode(CLINIC_ID, PATIENT_PHONE).orElseThrow();
        Notification notification = handoffs.notificationsForEpisode(episode.id()).get(0);
        assertThat(notification.status()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(notification.lastErrorCode()).isEqualTo("DISPATCH_ERROR");
    }

    @Test
    void noStaffContactIsRecordedAsVisibleFailure() {
        UUID episodeId = notifier.requested(request(Reason.UNRECOGNISED_TEXT, "fees?")).orElseThrow();

        List<Notification> notifications = handoffs.notificationsForEpisode(episodeId);
        assertThat(notifications).hasSize(1);
        assertThat(notifications.get(0).status()).isEqualTo(NotificationStatus.FAILED);
        assertThat(notifications.get(0).lastErrorCode())
                .isEqualTo(HandoffNotificationService.NO_STAFF_CONTACT_ERROR_CODE);
        assertThat(notifications.get(0).recipientPhone()).isNull();
        verify(messenger, never()).sendToStaff(any(), anyString(), anyString(), any());
        // Visible on the admin episode list with its notifications.
        assertThat(service.episodes(CLINIC_ID, EpisodeStatus.OPEN, 10))
                .extracting(Episode::id).containsExactly(episodeId);
    }

    @Test
    void unacknowledgedEpisodeEscalatesAfterClinicDelayUntilAcknowledged() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        service.updateEscalationMinutes(CLINIC_ID, 15);
        UUID episodeId = notifier.requested(request(Reason.UNRECOGNISED_TEXT, "fees?")).orElseThrow();
        verify(messenger, times(1)).sendToStaff(any(), anyString(), anyString(), any());

        clock.advance(Duration.ofMinutes(14));
        assertThat(service.escalateDue().escalated()).isZero();

        clock.advance(Duration.ofMinutes(1));
        assertThat(service.escalateDue().escalated()).isEqualTo(1);
        service.dispatchDue();
        verify(messenger, times(2)).sendToStaff(any(), anyString(), anyString(), any());
        // Same round never escalates twice.
        assertThat(service.escalateDue().escalated()).isZero();

        clock.advance(Duration.ofMinutes(15));
        assertThat(service.escalateDue().escalated()).isEqualTo(1);
        service.dispatchDue();
        List<Notification> notifications = handoffs.notificationsForEpisode(episodeId);
        assertThat(notifications).extracting(Notification::kind, Notification::escalationNumber,
                        Notification::status)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(NotificationKind.INITIAL, 0, NotificationStatus.SENT),
                        org.assertj.core.groups.Tuple.tuple(NotificationKind.ESCALATION, 1, NotificationStatus.SENT),
                        org.assertj.core.groups.Tuple.tuple(NotificationKind.ESCALATION, 2, NotificationStatus.SENT));
        assertThat(handoffs.findEpisode(CLINIC_ID, episodeId).orElseThrow().escalationCount())
                .isEqualTo(2);

        // Acknowledgement stops escalation and is idempotent.
        Episode acknowledged = service.acknowledge(CLINIC_ID, episodeId, "reception-1").orElseThrow();
        assertThat(acknowledged.status()).isEqualTo(EpisodeStatus.ACKNOWLEDGED);
        assertThat(acknowledged.acknowledgedBy()).isEqualTo("reception-1");
        assertThat(service.acknowledge(CLINIC_ID, episodeId, "reception-2").orElseThrow()
                .acknowledgedBy()).isEqualTo("reception-1");
        clock.advance(Duration.ofHours(2));
        assertThat(service.escalateDue().escalated()).isZero();
    }

    @Test
    void closingEpisodeStopsEscalationAndNextHandoffAlertsFresh() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        UUID first = notifier.requested(request(Reason.UNRECOGNISED_TEXT, "fees?")).orElseThrow();

        notifier.episodeEnded(CLINIC, PATIENT_PHONE, "PATIENT_LEFT_HANDOFF");
        assertThat(handoffs.findEpisode(CLINIC_ID, first).orElseThrow().status())
                .isEqualTo(EpisodeStatus.CLOSED);
        clock.advance(Duration.ofHours(1));
        assertThat(service.escalateDue().escalated()).isZero();

        UUID second = notifier.requested(request(Reason.RECEPTION_COMMAND, "reception")).orElseThrow();
        assertThat(second).isNotEqualTo(first);
        assertThat(handoffs.notificationsForEpisode(second)).hasSize(1)
                .allSatisfy(n -> assertThat(n.status()).isEqualTo(NotificationStatus.SENT));
        verify(messenger, times(2)).sendToStaff(any(), anyString(), anyString(), any());
    }

    @Test
    void emergencyDuringOpenEpisodeEscalatesImmediatelyOnce() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        UUID episodeId = notifier.requested(request(Reason.UNRECOGNISED_TEXT, "fees?")).orElseThrow();

        notifier.requested(request(Reason.EMERGENCY, "chest pain"));
        Episode episode = handoffs.findEpisode(CLINIC_ID, episodeId).orElseThrow();
        assertThat(episode.reason()).isEqualTo(Reason.EMERGENCY);
        assertThat(episode.lastMessageSummary()).isEqualTo("chest pain");
        assertThat(handoffs.notificationsForEpisode(episodeId))
                .extracting(Notification::kind, Notification::status)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(NotificationKind.INITIAL, NotificationStatus.SENT),
                        org.assertj.core.groups.Tuple.tuple(NotificationKind.ESCALATION, NotificationStatus.SENT));

        // Repeat emergency messages in the same episode do not re-notify.
        notifier.requested(request(Reason.EMERGENCY, "chest pain again"));
        assertThat(handoffs.notificationsForEpisode(episodeId)).hasSize(2);
        verify(messenger, times(2)).sendToStaff(any(), anyString(), anyString(), any());
    }

    @Test
    void logsMaskPatientAndStaffPhonesAndNeverCarryNameOrSummary() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        Logger notifierLogger = (Logger) LoggerFactory.getLogger(HandoffNotifier.class);
        Logger serviceLogger = (Logger) LoggerFactory.getLogger(HandoffNotificationService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        notifierLogger.addAppender(appender);
        serviceLogger.addAppender(appender);
        try {
            notifier.requested(request(Reason.UNRECOGNISED_TEXT, "my secret symptom details"));
        } finally {
            notifierLogger.detachAppender(appender);
            serviceLogger.detachAppender(appender);
            appender.stop();
        }
        String logs = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
        assertThat(logs).contains("****0001").contains("****0099");
        assertThat(logs).doesNotContain(PATIENT_PHONE).doesNotContain(STAFF_PHONE)
                .doesNotContain("Test Patient").doesNotContain("my secret symptom details");
    }

    @Test
    void deactivatedClinicDoesNotPileUpEscalations() {
        service.addContact(CLINIC_ID, "Reception desk", STAFF_PHONE);
        UUID episodeId = notifier.requested(request(Reason.UNRECOGNISED_TEXT, "fees?")).orElseThrow();
        jdbc.sql("UPDATE t_clinic_master SET is_active = FALSE WHERE id = :id")
                .param("id", CLINIC_ID).update();

        clock.advance(Duration.ofHours(1));
        assertThat(service.escalateDue().escalated()).isZero();
        assertThat(handoffs.notificationsForEpisode(episodeId)).hasSize(1);
    }

    @Test
    void contactConfigNormalisesPhoneAndReactivates() {
        var contact = service.addContact(CLINIC_ID, "Reception desk", "91 98000 00099");
        assertThat(contact.phoneE164()).isEqualTo(STAFF_PHONE);
        assertThat(service.deactivateContact(CLINIC_ID, contact.id())).isTrue();
        assertThat(service.contacts(CLINIC_ID, true)).isEmpty();

        var reactivated = service.addContact(CLINIC_ID, "Front desk", STAFF_PHONE);
        assertThat(reactivated.id()).isEqualTo(contact.id());
        assertThat(reactivated.active()).isTrue();
        assertThat(reactivated.label()).isEqualTo("Front desk");
    }

    /** DDL mirroring V2 (clinic/patient/inbound) + V12; the partial unique index is PostgreSQL-only. */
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
                            full_name VARCHAR(150), opted_out BOOLEAN NOT NULL DEFAULT FALSE)
                        """).update();
        jdbc.sql("CREATE TABLE t_appointment_master (id UUID PRIMARY KEY)").update();
        jdbc.sql("""
                        CREATE TABLE t_inbound_messages (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL,
                            wamid VARCHAR(128) NOT NULL UNIQUE, from_phone VARCHAR(20) NOT NULL,
                            msg_type VARCHAR(30) NOT NULL, text_body TEXT, interactive_id VARCHAR(100),
                            received_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_clinic_notification_contacts (
                            id UUID PRIMARY KEY, clinic_id UUID NOT NULL, label VARCHAR(150) NOT NULL,
                            phone_e164 VARCHAR(20) NOT NULL, is_active BOOLEAN NOT NULL DEFAULT TRUE,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            CONSTRAINT uq_clinic_notification_contact UNIQUE (clinic_id, phone_e164))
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
                            escalation_count INT NOT NULL DEFAULT 0, next_escalation_at TIMESTAMP WITH TIME ZONE,
                            acknowledged_at TIMESTAMP WITH TIME ZONE, acknowledged_by VARCHAR(150),
                            closed_at TIMESTAMP WITH TIME ZONE, close_reason VARCHAR(50),
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                        """).update();
        jdbc.sql("""
                        CREATE TABLE t_handoff_notifications (
                            id UUID PRIMARY KEY, episode_id UUID NOT NULL, clinic_id UUID NOT NULL,
                            staff_contact_id UUID, recipient_phone VARCHAR(20),
                            kind VARCHAR(20) NOT NULL, escalation_number INT NOT NULL DEFAULT 0,
                            idempotency_key VARCHAR(160) NOT NULL,
                            status VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
                            attempts INT NOT NULL DEFAULT 0,
                            next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            claimed_at TIMESTAMP WITH TIME ZONE, sent_at TIMESTAMP WITH TIME ZONE,
                            last_error_code VARCHAR(50), last_error_message TEXT,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                            CONSTRAINT uq_handoff_notification_key UNIQUE (idempotency_key))
                        """).update();
    }
}
