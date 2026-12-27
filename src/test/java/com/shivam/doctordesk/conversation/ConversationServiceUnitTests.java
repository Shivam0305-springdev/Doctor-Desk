package com.shivam.doctordesk.conversation;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Patient;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.ReschedulableAppointment;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.ChatSession;
import com.shivam.doctordesk.support.TestJson;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;

import static com.shivam.doctordesk.support.OutMsgs.allOptionIds;
import static com.shivam.doctordesk.support.OutMsgs.body;
import static com.shivam.doctordesk.support.OutMsgs.optionIds;
import static com.shivam.doctordesk.support.OutMsgs.optionTitles;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConversationServiceUnitTests {

    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final String PHONE = "+919800000001";
    private static final UUID SESSION_ID = UUID.randomUUID();
    private static final UUID PATIENT_ID = UUID.randomUUID();
    private static final Clinic CLINIC =
            new Clinic(UUID.randomUUID(), "Test Clinic", "pnid-1", "+91 80 0000 0000", ZONE, 15);
    private static final Doctor DR_A = new Doctor(UUID.randomUUID(), "Dr A", "General");
    private static final Doctor DR_B = new Doctor(UUID.randomUUID(), "Dr B", null);

    private ClinicRepository clinics;
    private BookingRepository booking;
    private SessionRepository sessions;
    private MessageLogRepository messageLog;
    private BookingService bookingService;
    private HandoffNotifier handoff;
    private com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository directory;
    private JsonSupport json;
    private ConversationService service;

    @BeforeEach
    void setUp() {
        clinics = mock(ClinicRepository.class);
        booking = mock(BookingRepository.class);
        sessions = mock(SessionRepository.class);
        messageLog = mock(MessageLogRepository.class);
        bookingService = mock(BookingService.class);
        handoff = mock(HandoffNotifier.class);
        json = TestJson.support();
        directory = mock(com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.class);
        service = new ConversationService(clinics, booking, sessions, messageLog, bookingService, handoff,
                directory, json);

        when(messageLog.insertInbound(eq(CLINIC.id()), any())).thenReturn(true);
        when(booking.resolvePatient(eq(CLINIC.id()), eq(PHONE), any())).thenReturn(new Patient(PATIENT_ID, "Test Patient", "PATIENT_CONFIRMED"));
        // Default: every horizon date has a bookable window (issue #32 tests override).
        when(booking.findBookableDates(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            LocalDate from = invocation.getArgument(2);
            LocalDate to = invocation.getArgument(3);
            if (from == null || to == null) {
                return List.of(); // re-stubbing with matchers invokes the old answer
            }
            java.util.List<LocalDate> dates = new java.util.ArrayList<>();
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                dates.add(d);
            }
            return dates;
        });
        when(clinics.findDoctor(CLINIC.id(), DR_A.id())).thenReturn(Optional.of(DR_A));
        when(clinics.findDoctor(CLINIC.id(), DR_B.id())).thenReturn(Optional.of(DR_B));
        givenSession(State.IDLE, SessionContext.empty(), Duration.ZERO);
    }

    // ------------------------------------------------------------------ fixtures

    private static LocalDate tomorrow() {
        return LocalDate.now(ZONE).plusDays(1);
    }

    private static String dateId(LocalDate date) {
        return "date_" + date;
    }

    /** Row ids of the date list: today plus the next 6 days, then the main-menu row. */
    private static List<String> dateListIds() {
        LocalDate today = LocalDate.now(ZONE);
        List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < 7; i++) {
            ids.add(dateId(today.plusDays(i)));
        }
        ids.add("menu");
        return ids;
    }

    private static InboundMessage text(String body) {
        return new InboundMessage("wamid-1", PHONE, Kind.TEXT, body, null, "TEXT");
    }

    private static InboundMessage reply(String id) {
        return new InboundMessage("wamid-1", PHONE, Kind.REPLY, "title", id, "INTERACTIVE");
    }

    private static InboundMessage media(String type) {
        return new InboundMessage("wamid-1", PHONE, Kind.UNSUPPORTED, null, null, type);
    }

    private static SlotWindow window(Doctor doctor, LocalDate date, int capacity, int booked) {
        return new SlotWindow(UUID.randomUUID(), doctor.id(), date, "W",
                LocalTime.of(10, 0), LocalTime.of(11, 0), capacity, booked);
    }

    private void givenSession(State state, SessionContext ctx, Duration age) {
        when(sessions.lockOrCreate(CLINIC.id(), PHONE)).thenReturn(
                new ChatSession(SESSION_ID, state.name(), json.toJson(ctx), OffsetDateTime.now().minus(age)));
    }

    private State savedState() {
        ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
        verify(sessions).save(eq(SESSION_ID), state.capture(), anyString());
        return State.valueOf(state.getValue());
    }

    private SessionContext savedContext() {
        ArgumentCaptor<String> ctx = ArgumentCaptor.forClass(String.class);
        verify(sessions).save(eq(SESSION_ID), anyString(), ctx.capture());
        return json.fromJson(ctx.getValue(), SessionContext.class);
    }

    /** Issue #25: exactly one staff-alert request, with clinic/patient/reason context. */
    private HandoffNotifier.HandoffRequest verifyHandoffRequested(Reason reason) {
        ArgumentCaptor<HandoffNotifier.HandoffRequest> captor =
                ArgumentCaptor.forClass(HandoffNotifier.HandoffRequest.class);
        verify(handoff).requested(captor.capture());
        HandoffNotifier.HandoffRequest request = captor.getValue();
        assertThat(request.clinic()).isEqualTo(CLINIC);
        assertThat(request.patientId()).isEqualTo(PATIENT_ID);
        assertThat(request.patientPhone()).isEqualTo(PHONE);
        assertThat(request.patientName()).isEqualTo("Test Patient");
        assertThat(request.reason()).isEqualTo(reason);
        return request;
    }

    // ------------------------------------------------------------------ pipeline

    @Test
    void duplicateInboundIsIgnoredWithoutTouchingSession() {
        when(messageLog.insertInbound(eq(CLINIC.id()), any())).thenReturn(false);

        assertThat(service.handle(CLINIC, text("hi"))).isEmpty();
        verifyNoInteractions(sessions);
        verify(booking, never()).resolvePatient(any(), any(), any());
    }

    @Test
    void corruptSessionContextIsResetInsteadOfFailing() {
        when(sessions.lockOrCreate(CLINIC.id(), PHONE)).thenReturn(
                new ChatSession(SESSION_ID, State.AWAITING_DATE.name(), "{broken", OffsetDateTime.now()));
        when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, DR_B));

        // Without a doctor in context the date step cannot continue, so booking restarts.
        service.handle(CLINIC, reply(dateId(tomorrow())));

        assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
        verify(booking, never()).findOpenWindows(any(), any(), any());
    }

    // ------------------------------------------------------------------ global commands

    @Nested
    class GlobalCommands {

        @ParameterizedTest
        @ValueSource(strings = {"hi", "Menu", "  HELLO ", "namaste"})
        void menuWordsShowMainMenu(String word) {
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, text(word));

            assertThat(out).hasSize(1);
            assertThat(optionIds(out.get(0))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
        }

        @Test
        void menuButtonShowsMainMenu() {
            List<OutMsg> out = service.handle(CLINIC, reply("menu"));

            assertThat(optionIds(out.get(0))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"I have chest pain", "heart attack!", "seene me dard ho raha hai", "saans nahi aa rahi",
                "behosh ho gaye"})
        void emergencyKeywordsGetEmergencyReplyAndKeepState(String message) {
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id());
            givenSession(State.AWAITING_DATE, ctx, Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, text(message));

            assertThat(out).hasSize(1);
            assertThat(body(out.get(0))).contains("112").contains(CLINIC.displayPhone());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(ctx);
            // Issue #25: staff are alerted immediately, state is unchanged.
            assertThat(verifyHandoffRequested(Reason.EMERGENCY).lastMessageSummary()).isEqualTo(message);
        }

        @Test
        void emergencyIsAnsweredEvenDuringHumanHandoff() {
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, text("accident"));

            assertThat(body(out.get(0))).contains("112");
            verifyHandoffRequested(Reason.EMERGENCY);
        }
    }

    // ------------------------------------------------------------------ human handoff

    @Nested
    class HumanHandoff {

        @Test
        void receptionButtonHandsOff() {
            List<OutMsg> out = service.handle(CLINIC, reply("reception"));

            assertThat(out).hasSize(1);
            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            verifyHandoffRequested(Reason.RECEPTION_COMMAND);
        }

        @ParameterizedTest
        @ValueSource(strings = {"talk to someone", "need a human", "connect me to reception"})
        void receptionKeywordsHandOff(String message) {
            service.handle(CLINIC, text(message));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            verifyHandoffRequested(Reason.RECEPTION_COMMAND);
        }

        @Test
        void unrecognisedFreeTextWhenIdleHandsOff() {
            service.handle(CLINIC, text("what are your fees?"));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
            verifyHandoffRequested(Reason.UNRECOGNISED_TEXT);
        }

        @Test
        void handoffAlertCarriesActiveAppointmentContext() {
            UUID appointmentId = UUID.randomUUID();
            when(booking.upcomingForPatient(eq(CLINIC.id()), eq(PATIENT_ID), any())).thenReturn(List.of(
                    new AppointmentView(appointmentId, "Dr A", tomorrow(),
                            LocalTime.of(10, 0), LocalTime.of(11, 0), 1, null)));

            service.handle(CLINIC, text("what are your fees?"));

            HandoffNotifier.HandoffRequest request = verifyHandoffRequested(Reason.UNRECOGNISED_TEXT);
            assertThat(request.lastMessageSummary()).isEqualTo("what are your fees?");
            assertThat(request.activeAppointmentId()).isEqualTo(appointmentId);
            assertThat(request.appointmentSummary()).contains("Dr A").contains("10:00 AM - 11:00 AM");
        }

        @Test
        void unrecognisedFreeTextAfterBookingHandsOff() {
            givenSession(State.BOOKED_EXPECTED, SessionContext.empty(), Duration.ZERO);

            service.handle(CLINIC, text("thanks, see you"));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            verifyHandoffRequested(Reason.UNRECOGNISED_TEXT);
        }

        @ParameterizedTest
        @EnumSource(value = State.class, names = {"AWAITING_DOCTOR", "AWAITING_WINDOW", "AWAITING_CONFIRM"})
        void freeTextMidBookingHandsOff(State state) {
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id()).withDate(tomorrow().toString());
            givenSession(state, ctx, Duration.ZERO);

            // Contains "doctor", which would start booking from IDLE, but booking keywords are ignored mid-flow.
            service.handle(CLINIC, text("which doctor is best for knee pain"));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
            verifyHandoffRequested(Reason.UNRECOGNISED_TEXT);
        }

        @ParameterizedTest
        @ValueSource(strings = {"IMAGE", "AUDIO", "LOCATION", "UNKNOWN"})
        void unsupportedMediaHandsOff(String type) {
            givenSession(State.AWAITING_WINDOW, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);

            service.handle(CLINIC, media(type));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            verifyHandoffRequested(Reason.UNSUPPORTED_MEDIA);
        }

        @Test
        void botStaysSilentDuringHandoff() {
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ofHours(1));

            assertThat(service.handle(CLINIC, text("are you there?"))).isEmpty();
            assertThat(service.handle(CLINIC, reply("book"))).isEmpty();

            verify(sessions, never()).save(any(), any(), any());
            verify(sessions, org.mockito.Mockito.times(2)).touchInbound(SESSION_ID);
            // Issue #25: repeat messages record activity but never re-notify staff.
            verify(handoff, org.mockito.Mockito.times(2)).patientMessagedDuringHandoff(CLINIC, PHONE);
            verify(handoff, never()).requested(any());
        }

        @Test
        void menuWordEndsHandoff() {
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ofHours(1));

            List<OutMsg> out = service.handle(CLINIC, text("menu"));

            assertThat(optionIds(out.get(0))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verify(handoff).episodeEnded(CLINIC, PHONE, "PATIENT_LEFT_HANDOFF");
            verify(handoff, never()).requested(any());
        }

        @Test
        void cancelFromUnavailabilityNoticeIsHandledDuringHandoff() {
            // Issue #15: the notice's cancelyes_<id> button must not be
            // swallowed by the handoff silence.
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ofHours(1));
            UUID appointmentId = UUID.randomUUID();
            when(bookingService.cancel(CLINIC.id(), PATIENT_ID, appointmentId)).thenReturn(true);

            List<OutMsg> out = service.handle(CLINIC, reply("cancelyes_" + appointmentId));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("cancelled");
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verify(bookingService).cancel(CLINIC.id(), PATIENT_ID, appointmentId);
            verify(handoff).episodeEnded(CLINIC, PHONE, "PATIENT_LEFT_HANDOFF");
            verify(handoff, never()).requested(any());
        }

        @Test
        void staleCancelDuringHandoffGetsClearReplyInsteadOfSilence() {
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ofHours(1));
            UUID appointmentId = UUID.randomUUID();
            when(bookingService.cancel(CLINIC.id(), PATIENT_ID, appointmentId)).thenReturn(false);

            List<OutMsg> out = service.handle(CLINIC, reply("cancelyes_" + appointmentId));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("no longer active").contains("No change was made");
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verify(handoff).episodeEnded(CLINIC, PHONE, "PATIENT_LEFT_HANDOFF");
            verify(handoff, never()).requested(any());
        }

        @Test
        void handoffExpiresAfterTwelveHours() {
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ofHours(13));

            // A stale button would be ignored during handoff; after expiry it falls back to the menu.
            List<OutMsg> out = service.handle(CLINIC, reply("some_old_button"));

            assertThat(optionIds(out.get(0))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verify(handoff).episodeEnded(CLINIC, PHONE, "HANDOFF_TIMEOUT");
        }
    }

    // ------------------------------------------------------------------ stale / invalid template taps

    @Nested
    class StaleButtons {

        @Test
        void unknownButtonWhenIdleShowsMenuInsteadOfHandoff() {
            List<OutMsg> out = service.handle(CLINIC, reply("date_today"));

            assertThat(optionIds(out.get(0))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verifyNoInteractions(handoff);
        }

        @Test
        void invalidDoctorButtonRepromptsDoctorList() {
            givenSession(State.AWAITING_DOCTOR, SessionContext.empty(), Duration.ZERO);
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, DR_B));

            List<OutMsg> out = service.handle(CLINIC, reply("doc_" + UUID.randomUUID()));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(0))).isEmpty();
            assertThat(optionIds(out.get(1))).containsExactly("doc_" + DR_A.id(), "doc_" + DR_B.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            verifyNoInteractions(handoff);
        }

        @Test
        void invalidDateButtonRepromptsDateChoice() {
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, reply("date_next_year"));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            verifyNoInteractions(handoff);
        }

        @Test
        void windowFromAnotherDateRepromptsWindowList() {
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id()).withDate(tomorrow().toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow other = window(DR_A, tomorrow().plusDays(3), 5, 0);
            SlotWindow open = window(DR_A, tomorrow(), 5, 0);
            when(booking.findWindow(CLINIC.id(), other.id())).thenReturn(Optional.of(other));
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of(open));

            List<OutMsg> out = service.handle(CLINIC, reply("win_" + other.id()));

            assertThat(optionIds(out.get(1))).containsExactly("win_" + open.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            verifyNoInteractions(handoff);
        }

        @Test
        void unknownButtonOnConfirmRepromptsConfirmation() {
            SlotWindow w = window(DR_A, tomorrow(), 5, 0);
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id())
                    .withDate(tomorrow().toString()).withWindow(w.id().toString());
            givenSession(State.AWAITING_CONFIRM, ctx, Duration.ZERO);
            when(booking.findWindow(CLINIC.id(), w.id())).thenReturn(Optional.of(w));

            List<OutMsg> out = service.handle(CLINIC, reply("yes_please"));

            assertThat(optionIds(out.get(1))).containsExactly("confirm_yes", "confirm_change", "menu");
            assertThat(savedState()).isEqualTo(State.AWAITING_CONFIRM);
            verify(bookingService, never()).book(any(), any(), any(), any(), any());
        }
    }

    // ------------------------------------------------------------------ booking flow

    @Nested
    class BookingFlow {

        @Test
        void bookWithSeveralDoctorsShowsDoctorList() {
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, DR_B));

            List<OutMsg> out = service.handle(CLINIC, reply("book"));

            assertThat(optionIds(out.get(0))).containsExactly("doc_" + DR_A.id(), "doc_" + DR_B.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
        }

        @Test
        void bookingKeywordInIdleStartsBooking() {
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, DR_B));

            service.handle(CLINIC, text("I want to book an appointment"));

            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            verifyNoInteractions(handoff);
        }

        @Test
        void bookWithSingleDoctorSkipsDoctorChoice() {
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A));

            List<OutMsg> out = service.handle(CLINIC, reply("book"));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext().doctorId()).isEqualTo(DR_A.id().toString());
        }

        @Test
        void bookWithNoDoctorsReturnsToMenu() {
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of());

            List<OutMsg> out = service.handle(CLINIC, reply("book"));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @Test
        void choosingDoctorMovesToDate() {
            givenSession(State.AWAITING_DOCTOR, SessionContext.empty(), Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, reply("doc_" + DR_B.id()));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(new SessionContext(DR_B.id().toString(), null, null));
        }

        @Test
        void choosingDateWithOpenWindowsShowsWindows() {
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);
            SlotWindow w1 = window(DR_A, tomorrow(), 5, 1);
            SlotWindow w2 = window(DR_A, tomorrow(), 5, 4);
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of(w1, w2));

            List<OutMsg> out = service.handle(CLINIC, reply(dateId(tomorrow())));

            assertThat(optionIds(out.get(0))).containsExactly("win_" + w1.id(), "win_" + w2.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            assertThat(savedContext().date()).isEqualTo(tomorrow().toString());
        }

        @Test
        void todayHidesWindowsThatHaveAlreadyEnded() {
            LocalDate today = LocalDate.now(ZONE);
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);
            SlotWindow ended = new SlotWindow(UUID.randomUUID(), DR_A.id(), today, "E",
                    LocalTime.MIN, LocalTime.MIN.plusNanos(1), 5, 0);
            SlotWindow later = new SlotWindow(UUID.randomUUID(), DR_A.id(), today, "L",
                    LocalTime.of(23, 58), LocalTime.MAX, 5, 0);
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), today)).thenReturn(List.of(ended, later));

            List<OutMsg> out = service.handle(CLINIC, reply(dateId(today)));

            assertThat(allOptionIds(out)).contains("win_" + later.id()).doesNotContain("win_" + ended.id());
        }

        @Test
        void dateListOnlyOffersDatesWithBookableWindows() {
            // Issue #32: today and +2 have no bookable window (weekly off /
            // holiday / all past), so they are not offered, and the first
            // offered date is still labelled Tomorrow, not Today.
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A));
            when(booking.findBookableDates(any(), any(), any(), any(), any()))
                    .thenReturn(List.of(tomorrow(), tomorrow().plusDays(2)));

            List<OutMsg> out = service.handle(CLINIC, reply("book"));

            assertThat(optionIds(out.get(0))).containsExactly(
                    dateId(tomorrow()), dateId(tomorrow().plusDays(2)), "menu");
            assertThat(optionTitles(out.get(0)).get(0)).startsWith("Tomorrow");
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
        }

        @Test
        void dateListWithNoBookableDatesSaysSoPlainly() {
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A));
            when(booking.findBookableDates(any(), any(), any(), any(), any()))
                    .thenReturn(List.of());

            List<OutMsg> out = service.handle(CLINIC, reply("book"));

            assertThat(optionIds(out.get(0))).containsExactly("menu");
            assertThat(body(out.get(0))).contains("no available slots in the next 7 days");
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
        }

        @Test
        void staleTapOnPastWindowTodayBouncesToWindowList() {
            LocalDate today = LocalDate.now(ZONE);
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id()).withDate(today.toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow ended = new SlotWindow(UUID.randomUUID(), DR_A.id(), today, "E",
                    LocalTime.MIN, LocalTime.MIN.plusNanos(1), 5, 0);
            SlotWindow later = new SlotWindow(UUID.randomUUID(), DR_A.id(), today, "L",
                    LocalTime.of(23, 58), LocalTime.MAX, 5, 0);
            when(booking.findWindow(CLINIC.id(), ended.id())).thenReturn(Optional.of(ended));
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), today)).thenReturn(List.of(ended, later));

            List<OutMsg> out = service.handle(CLINIC, reply("win_" + ended.id()));

            assertThat(body(out.get(0))).contains("already passed");
            assertThat(optionIds(out.get(1))).containsExactly("win_" + later.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            verify(bookingService, never()).book(any(), any(), any(), any(), any());
        }

        @Test
        void choosingDateWithoutWindowsOffersAnotherDay() {
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of());

            List<OutMsg> out = service.handle(CLINIC, reply(dateId(tomorrow())));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext().date()).isNull();
        }

        @Test
        void choosingWindowWithSeatsMovesToConfirm() {
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id()).withDate(tomorrow().toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow w = window(DR_A, tomorrow(), 5, 2);
            when(booking.findWindow(CLINIC.id(), w.id())).thenReturn(Optional.of(w));

            List<OutMsg> out = service.handle(CLINIC, reply("win_" + w.id()));

            assertThat(optionIds(out.get(0))).containsExactly("confirm_yes", "confirm_change", "menu");
            assertThat(savedState()).isEqualTo(State.AWAITING_CONFIRM);
            assertThat(savedContext().windowId()).isEqualTo(w.id().toString());
        }

        @Test
        void choosingWindowThatJustFilledShowsRemainingWindows() {
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id()).withDate(tomorrow().toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow full = window(DR_A, tomorrow(), 5, 5);
            SlotWindow open = window(DR_A, tomorrow(), 5, 0);
            when(booking.findWindow(CLINIC.id(), full.id())).thenReturn(Optional.of(full));
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of(open));

            List<OutMsg> out = service.handle(CLINIC, reply("win_" + full.id()));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactly("win_" + open.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
        }


        @Test
        void profileNameIsConfirmedBeforeFirstBookingConfirm() {
            when(booking.resolvePatient(eq(CLINIC.id()), eq(PHONE), any()))
                    .thenReturn(new Patient(PATIENT_ID, "Rahul Sharma", "WHATSAPP_PROFILE"));
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id()).withDate(tomorrow().toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow w = window(DR_A, tomorrow(), 5, 0);
            when(booking.findWindow(CLINIC.id(), w.id())).thenReturn(Optional.of(w));
            List<OutMsg> out = service.handle(CLINIC, reply("win_" + w.id()));
            assertThat(body(out.get(0))).contains("Rahul Sharma");
            assertThat(optionIds(out.get(0))).containsExactly("name_yes", "name_change", "menu");
            assertThat(savedState()).isEqualTo(State.AWAITING_NAME_CONFIRM);
        }

        @Test
        void confirmingProfileNameStoresPatientConfirmedAndContinues() {
            when(booking.resolvePatient(eq(CLINIC.id()), eq(PHONE), any()))
                    .thenReturn(new Patient(PATIENT_ID, "Rahul Sharma", "WHATSAPP_PROFILE"));
            SlotWindow w = window(DR_A, tomorrow(), 5, 0);
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id())
                    .withDate(tomorrow().toString()).withWindow(w.id().toString());
            givenSession(State.AWAITING_NAME_CONFIRM, ctx, Duration.ZERO);
            when(booking.findWindow(CLINIC.id(), w.id())).thenReturn(Optional.of(w));
            List<OutMsg> out = service.handle(CLINIC, reply("name_yes"));
            verify(booking).confirmPatientName(CLINIC.id(), PATIENT_ID, "Rahul Sharma");
            assertThat(optionIds(out.get(0))).containsExactly("confirm_yes", "confirm_change", "menu");
            assertThat(savedState()).isEqualTo(State.AWAITING_CONFIRM);
        }

        @Test
        void typedNameIsValidatedAndStored() {
            SlotWindow w = window(DR_A, tomorrow(), 5, 0);
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id())
                    .withDate(tomorrow().toString()).withWindow(w.id().toString());
            givenSession(State.AWAITING_NAME_INPUT, ctx, Duration.ZERO);
            when(booking.findWindow(CLINIC.id(), w.id())).thenReturn(Optional.of(w));
            List<OutMsg> out = service.handle(CLINIC, text("Priya Nair"));
            verify(booking).confirmPatientName(CLINIC.id(), PATIENT_ID, "Priya Nair");
            assertThat(savedState()).isEqualTo(State.AWAITING_CONFIRM);
        }

        @Test
        void invalidTypedNameReprompts() {
            givenSession(State.AWAITING_NAME_INPUT, SessionContext.empty(), Duration.ZERO);
            List<OutMsg> out = service.handle(CLINIC, text("123"));
            assertThat(body(out.get(0))).contains("valid full name");
            assertThat(savedState()).isEqualTo(State.AWAITING_NAME_INPUT);
            verify(booking, never()).confirmPatientName(any(), any(), any());
        }

        private SlotWindow givenAwaitingConfirm() {
            SlotWindow w = window(DR_A, tomorrow(), 5, 2);
            SessionContext ctx = SessionContext.empty().withDoctor(DR_A.id())
                    .withDate(tomorrow().toString()).withWindow(w.id().toString());
            givenSession(State.AWAITING_CONFIRM, ctx, Duration.ZERO);
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of(w));
            return w;
        }

        @Test
        void confirmBooksAppointment() {
            SlotWindow w = givenAwaitingConfirm();
            UUID appointmentId = UUID.randomUUID();
            when(bookingService.book(CLINIC.id(), PATIENT_ID, DR_A.id(), w.id(), "Dr A")).thenReturn(
                    new BookingService.Booked(appointmentId, 3, "Expected ~10:20 AM (subject to queue)",
                            tomorrow(), w.start(), w.end(), "Dr A"));

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(out).hasSize(1);
            assertThat(out.get(0).appointmentId()).isEqualTo(appointmentId);
            assertThat(body(out.get(0))).contains("Queue number: 3");
            assertThat(savedState()).isEqualTo(State.BOOKED_EXPECTED);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
        }

        @Test
        void confirmWhenWindowFilledGoesBackToWindows() {
            SlotWindow w = givenAwaitingConfirm();
            when(bookingService.book(any(), any(), any(), any(), any())).thenReturn(new BookingService.Full());

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactly("win_" + w.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            assertThat(savedContext().windowId()).isNull();
        }

        @Test
        void confirmWhenAlreadyBookedEndsFlow() {
            givenAwaitingConfirm();
            when(bookingService.book(any(), any(), any(), any(), any())).thenReturn(new BookingService.AlreadyBooked());

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(optionIds(out.get(0))).containsExactly("myappts", "menu");
            assertThat(savedState()).isEqualTo(State.BOOKED_EXPECTED);
        }

        @Test
        void confirmWithMissingContextRestartsBooking() {
            givenSession(State.AWAITING_CONFIRM, SessionContext.empty(), Duration.ZERO);
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, DR_B));

            service.handle(CLINIC, reply("confirm_yes"));

            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            verify(bookingService, never()).book(any(), any(), any(), any(), any());
        }

        @Test
        void changeSlotReturnsToWindows() {
            SlotWindow w = givenAwaitingConfirm();

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_change"));

            assertThat(optionIds(out.get(0))).containsExactly("win_" + w.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
        }

        @Test
        void bookingFlowExpiresAfterThirtyMinutes() {
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ofMinutes(31));

            List<OutMsg> out = service.handle(CLINIC, reply(dateId(tomorrow())));

            assertThat(optionIds(out.get(0))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verify(booking, never()).findOpenWindows(any(), any(), any());
        }
    }

    // ------------------------------------------------------------------ date step (list + typed dates)

    @Nested
    class DateStep {

        @BeforeEach
        void awaitingDate() {
            givenSession(State.AWAITING_DATE, SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);
        }

        private SlotWindow givenWindowOn(LocalDate date) {
            SlotWindow w = window(DR_A, date, 5, 0);
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), date)).thenReturn(List.of(w));
            return w;
        }

        @Test
        void doctorStepShowsSevenDatesAndMenuRow() {
            givenSession(State.AWAITING_DOCTOR, SessionContext.empty(), Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, reply("doc_" + DR_A.id()));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(body(out.get(0))).contains("type a date");
        }

        @Test
        void listRowForLastBookableDayShowsWindows() {
            LocalDate last = LocalDate.now(ZONE).plusDays(6);
            SlotWindow w = givenWindowOn(last);

            List<OutMsg> out = service.handle(CLINIC, reply(dateId(last)));

            assertThat(optionIds(out.get(0))).containsExactly("win_" + w.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            assertThat(savedContext().date()).isEqualTo(last.toString());
        }

        @ParameterizedTest
        @ValueSource(strings = {"date_today", "date_tomorrow"})
        void legacyTodayTomorrowButtonsStillWork(String id) {
            LocalDate date = id.equals("date_today") ? LocalDate.now(ZONE) : tomorrow();
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), date)).thenReturn(List.of());

            service.handle(CLINIC, reply(id));

            verify(booking).findOpenWindows(CLINIC.id(), DR_A.id(), date);
        }

        @Test
        void typedNumericDateShowsWindows() {
            LocalDate date = LocalDate.now(ZONE).plusDays(3);
            SlotWindow w = givenWindowOn(date);

            List<OutMsg> out = service.handle(CLINIC, text(date.getDayOfMonth() + "/" + date.getMonthValue()));

            assertThat(optionIds(out.get(0))).containsExactly("win_" + w.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            verifyNoInteractions(handoff);
        }

        @Test
        void typedKalMeansTomorrow() {
            SlotWindow w = givenWindowOn(tomorrow());

            List<OutMsg> out = service.handle(CLINIC, text("Kal"));

            assertThat(optionIds(out.get(0))).containsExactly("win_" + w.id());
        }

        @Test
        void typedDateBeyondSevenDaysIsRejected() {
            LocalDate tooFar = LocalDate.now(ZONE).plusDays(7);

            List<OutMsg> out = service.handle(CLINIC,
                    text(tooFar.getDayOfMonth() + "/" + tooFar.getMonthValue() + "/" + tooFar.getYear()));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("can be booked from");
            assertThat(optionIds(out.get(1))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            verify(booking, never()).findOpenWindows(any(), any(), any());
        }

        @Test
        void staleRowForPastDateIsRejected() {
            List<OutMsg> out = service.handle(CLINIC, reply(dateId(LocalDate.now(ZONE).minusDays(1))));

            assertThat(body(out.get(0))).contains("can be booked from");
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"what are your fees?", "next week", "31/02", "abc"})
        void unreadableTextRepromptsInsteadOfHandingOff(String message) {
            List<OutMsg> out = service.handle(CLINIC, text(message));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("couldn't read that date");
            assertThat(optionIds(out.get(1))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            verifyNoInteractions(handoff);
        }

        @Test
        void receptionRequestStillHandsOffAtDateStep() {
            service.handle(CLINIC, text("talk to reception"));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
            verifyHandoffRequested(Reason.RECEPTION_COMMAND);
        }

        @Test
        void unsupportedMediaStillHandsOffAtDateStep() {
            service.handle(CLINIC, media("IMAGE"));

            assertThat(savedState()).isEqualTo(State.HUMAN_HANDOFF);
        }
    }

    // ------------------------------------------------------------------ reschedule (issue #17)

    @Nested
    class RescheduleFlow {

        private final UUID originalId = UUID.randomUUID();
        private final Doctor drC = new Doctor(UUID.randomUUID(), "Dr C", "general");
        private final Doctor drD = new Doctor(UUID.randomUUID(), "Dr D", "ENT");
        private final Doctor drE = new Doctor(UUID.randomUUID(), "Dr E", "General");

        private void givenReschedulable(Doctor originalDoctor, String specialization) {
            when(booking.findRescheduleRequired(CLINIC.id(), PATIENT_ID, originalId)).thenReturn(
                    Optional.of(new ReschedulableAppointment(originalId, originalDoctor.id(),
                            originalDoctor.name(), specialization, tomorrow(),
                            LocalTime.of(10, 0), LocalTime.of(11, 0))));
        }

        private SessionContext rescheduleCtx(Doctor doctor) {
            return SessionContext.empty().withDoctor(doctor.id())
                    .withRescheduleAppointment(originalId);
        }

        private static List<String> dateListIdsWithChangeDoctor() {
            List<String> ids = new java.util.ArrayList<>(dateListIds());
            ids.add(ids.size() - 1, "change_doctor");
            return ids;
        }

        @Test
        void reschedulePreselectsOriginalDoctorAndOffersSameSpecializationAlternatives() {
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(drD, drC, DR_A));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIdsWithChangeDoctor());
            assertThat(body(out.get(0))).contains("Rescheduling").contains("stays in place")
                    .contains("Dr A");
            verify(bookingService, never()).book(any(), any(), any(), any(), any());
            verify(bookingService, never()).reschedule(any(), any(), any(), any(), any(), any());
        }

        @Test
        void rescheduleWithoutAlternativesHasNoChangeDoctorRow() {
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, DR_B));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
        }

        @Test
        void rescheduleWithBlankSpecializationSupportsNoAlternatives() {
            givenReschedulable(DR_A, null);
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, drC));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
        }

        @Test
        void staleRescheduleTapGetsClearReplyAndMenu() {
            when(booking.findRescheduleRequired(CLINIC.id(), PATIENT_ID, originalId))
                    .thenReturn(Optional.empty());

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("can no longer be rescheduled")
                    .contains("No further change was made");
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
            verify(bookingService, never()).reschedule(any(), any(), any(), any(), any(), any());
            verifyNoInteractions(handoff);
        }

        @Test
        void malformedRescheduleTapGetsStaleReplyWithoutLookup() {
            List<OutMsg> out = service.handle(CLINIC, reply("resched_not-a-uuid"));

            assertThat(body(out.get(0))).contains("can no longer be rescheduled");
            assertThat(savedState()).isEqualTo(State.IDLE);
            verify(booking, never()).findRescheduleRequired(any(), any(), any());
        }

        @Test
        void rescheduleFromNoticeIsHandledDuringHandoff() {
            givenSession(State.HUMAN_HANDOFF, SessionContext.empty(), Duration.ofHours(1));
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
            verify(handoff).episodeEnded(CLINIC, PHONE, "PATIENT_LEFT_HANDOFF");
            verify(handoff, never()).requested(any());
        }

        @Test
        void changeDoctorListsOriginalAndSameSpecializationAlternativesOnly() {
            givenSession(State.AWAITING_DATE, rescheduleCtx(DR_A), Duration.ZERO);
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, drC, drD));

            List<OutMsg> out = service.handle(CLINIC, reply("change_doctor"));

            assertThat(optionIds(out.get(0))).containsExactly("doc_" + DR_A.id(), "doc_" + drC.id());
            assertThat(body(out.get(0))).contains("stays in place");
            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
        }

        @Test
        void choosingAlternativeDoctorKeepsOriginalInContext() {
            givenSession(State.AWAITING_DOCTOR, rescheduleCtx(DR_A), Duration.ZERO);
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, drC, drD));

            List<OutMsg> out = service.handle(CLINIC, reply("doc_" + drC.id()));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIdsWithChangeDoctor());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(drC));
        }

        @Test
        void choosingNonAlternativeDoctorRepromptsRescheduleDoctorList() {
            givenSession(State.AWAITING_DOCTOR, rescheduleCtx(DR_A), Duration.ZERO);
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, drC, drD));

            List<OutMsg> out = service.handle(CLINIC, reply("doc_" + drD.id()));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactly("doc_" + DR_A.id(), "doc_" + drC.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
        }

        @Test
        void doctorChoiceAfterOriginalTurnedStaleGetsStaleReply() {
            givenSession(State.AWAITING_DOCTOR, rescheduleCtx(DR_A), Duration.ZERO);
            when(booking.findRescheduleRequired(CLINIC.id(), PATIENT_ID, originalId))
                    .thenReturn(Optional.empty());

            List<OutMsg> out = service.handle(CLINIC, reply("doc_" + drC.id()));

            assertThat(body(out.get(0))).contains("can no longer be rescheduled");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @Test
        void originalDoctorInactiveWithSeveralAlternativesShowsDoctorList() {
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(drC, drE, drD));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(optionIds(out.get(0))).containsExactly("doc_" + drC.id(), "doc_" + drE.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            assertThat(savedContext()).isEqualTo(
                    SessionContext.empty().withRescheduleAppointment(originalId));
        }

        @Test
        void originalDoctorInactiveWithOneAlternativePreselectsIt() {
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(drC, drD));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(body(out.get(0))).contains("Dr A is currently unavailable")
                    .contains("Dr C").contains("stays in place");
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(drC));
        }

        @Test
        void noDoctorAvailableToRescheduleLeavesOriginalUnchanged() {
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(drD));

            List<OutMsg> out = service.handle(CLINIC, reply("resched_" + originalId));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("no doctor is currently available")
                    .contains("nothing was changed");
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @Test
        void changeDoctorWhenAlternativesDisappearedReturnsToDates() {
            givenSession(State.AWAITING_DATE, rescheduleCtx(DR_A), Duration.ZERO);
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A));

            List<OutMsg> out = service.handle(CLINIC, reply("change_doctor"));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("No other doctor")
                    .contains("has not been changed");
            assertThat(optionIds(out.get(1))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
        }

        @Test
        void changeDoctorAfterOriginalTurnedStaleGetsStaleReply() {
            givenSession(State.AWAITING_DATE, rescheduleCtx(DR_A), Duration.ZERO);
            when(booking.findRescheduleRequired(CLINIC.id(), PATIENT_ID, originalId))
                    .thenReturn(Optional.empty());

            List<OutMsg> out = service.handle(CLINIC, reply("change_doctor"));

            assertThat(body(out.get(0))).contains("can no longer be rescheduled");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @Test
        void changeDoctorRowOutsideRescheduleRepromptsDates() {
            givenSession(State.AWAITING_DATE,
                    SessionContext.empty().withDoctor(DR_A.id()), Duration.ZERO);

            List<OutMsg> out = service.handle(CLINIC, reply("change_doctor"));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
        }

        @Test
        void dateWithoutSlotsDuringRescheduleKeepsChangeDoctorRow() {
            givenSession(State.AWAITING_DATE, rescheduleCtx(DR_A), Duration.ZERO);
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, drC));
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of());

            List<OutMsg> out = service.handle(CLINIC, reply(dateId(tomorrow())));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIdsWithChangeDoctor());
            assertThat(body(out.get(0))).contains("no available slots");
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext().rescheduleAppointmentId()).isEqualTo(originalId.toString());
        }

        @Test
        void doctorGoingInactiveMidFlowOffersAlternativesOnReprompt() {
            givenSession(State.AWAITING_DATE, rescheduleCtx(DR_A), Duration.ZERO);
            when(clinics.findDoctor(CLINIC.id(), DR_A.id())).thenReturn(Optional.empty());
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(drC, drE));

            List<OutMsg> out = service.handle(CLINIC, reply("date_next_year"));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactly("doc_" + drC.id(), "doc_" + drE.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_DOCTOR);
            assertThat(savedContext().rescheduleAppointmentId()).isEqualTo(originalId.toString());
        }

        @Test
        void windowFillingDuringRescheduleSaysOriginalStillInPlace() {
            SessionContext ctx = rescheduleCtx(DR_A).withDate(tomorrow().toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow full = window(DR_A, tomorrow(), 5, 5);
            SlotWindow open = window(DR_A, tomorrow(), 5, 0);
            when(booking.findWindow(CLINIC.id(), full.id())).thenReturn(Optional.of(full));
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of(open));

            List<OutMsg> out = service.handle(CLINIC, reply("win_" + full.id()));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("now full").contains("still in place");
            assertThat(optionIds(out.get(1))).containsExactly("win_" + open.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            assertThat(savedContext().rescheduleAppointmentId()).isEqualTo(originalId.toString());
        }

        @Test
        void confirmPromptExplainsOriginalCancelledOnlyOnBooking() {
            SessionContext ctx = rescheduleCtx(DR_A).withDate(tomorrow().toString());
            givenSession(State.AWAITING_WINDOW, ctx, Duration.ZERO);
            SlotWindow w = window(DR_A, tomorrow(), 5, 2);
            when(booking.findWindow(CLINIC.id(), w.id())).thenReturn(Optional.of(w));

            List<OutMsg> out = service.handle(CLINIC, reply("win_" + w.id()));

            assertThat(body(out.get(0))).contains("confirm your new appointment")
                    .contains("cancelled only when this new slot is booked");
            assertThat(optionIds(out.get(0))).containsExactly("confirm_yes", "confirm_change", "menu");
            assertThat(savedState()).isEqualTo(State.AWAITING_CONFIRM);
        }

        private SlotWindow givenAwaitingRescheduleConfirm() {
            SlotWindow w = window(DR_A, tomorrow(), 5, 2);
            SessionContext ctx = rescheduleCtx(DR_A).withDate(tomorrow().toString())
                    .withWindow(w.id().toString());
            givenSession(State.AWAITING_CONFIRM, ctx, Duration.ZERO);
            when(booking.findOpenWindows(CLINIC.id(), DR_A.id(), tomorrow())).thenReturn(List.of(w));
            return w;
        }

        @Test
        void confirmReschedulesAtomicallyAndReportsPreviousCancelled() {
            SlotWindow w = givenAwaitingRescheduleConfirm();
            UUID replacementId = UUID.randomUUID();
            when(bookingService.reschedule(CLINIC.id(), PATIENT_ID, originalId, DR_A.id(), w.id(), "Dr A"))
                    .thenReturn(new BookingService.Rescheduled(new BookingService.Booked(
                            replacementId, 3, "Expected ~10:20 AM (subject to queue)",
                            tomorrow(), w.start(), w.end(), "Dr A")));

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(out).hasSize(1);
            assertThat(out.get(0).appointmentId()).isEqualTo(replacementId);
            assertThat(body(out.get(0))).contains("Appointment rescheduled")
                    .contains("previous appointment has been cancelled");
            assertThat(savedState()).isEqualTo(State.BOOKED_EXPECTED);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
            verify(bookingService, never()).book(any(), any(), any(), any(), any());
        }

        @Test
        void confirmWhenReplacementFullKeepsOriginalAndChoosesAgain() {
            SlotWindow w = givenAwaitingRescheduleConfirm();
            when(bookingService.reschedule(any(), any(), any(), any(), any(), any()))
                    .thenReturn(new BookingService.Full());

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("now full").contains("still in place");
            assertThat(optionIds(out.get(1))).containsExactly("win_" + w.id());
            assertThat(savedState()).isEqualTo(State.AWAITING_WINDOW);
            assertThat(savedContext().windowId()).isNull();
            assertThat(savedContext().rescheduleAppointmentId()).isEqualTo(originalId.toString());
        }

        @Test
        void confirmWhenAlreadyBookedThatDayKeepsOriginalAndChoosesAnotherDay() {
            givenAwaitingRescheduleConfirm();
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A, drC));
            when(bookingService.reschedule(any(), any(), any(), any(), any(), any()))
                    .thenReturn(new BookingService.AlreadyBooked());

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("already have an appointment")
                    .contains("nothing was changed").contains("still needs rescheduling");
            assertThat(optionIds(out.get(1))).containsExactlyElementsOf(dateListIdsWithChangeDoctor());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext().date()).isNull();
            assertThat(savedContext().rescheduleAppointmentId()).isEqualTo(originalId.toString());
        }

        @Test
        void confirmWhenOriginalTurnedStaleGetsClearReplyAndMenu() {
            givenAwaitingRescheduleConfirm();
            when(bookingService.reschedule(any(), any(), any(), any(), any(), any()))
                    .thenReturn(new BookingService.Stale());

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("can no longer be rescheduled")
                    .contains("No further change was made");
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
            assertThat(savedState()).isEqualTo(State.IDLE);
            assertThat(savedContext()).isEqualTo(SessionContext.empty());
        }

        @Test
        void confirmWithBrokenRescheduleContextReentersRescheduleFlow() {
            givenSession(State.AWAITING_CONFIRM, rescheduleCtx(DR_A), Duration.ZERO);
            givenReschedulable(DR_A, "General");
            when(clinics.findActiveDoctors(CLINIC.id())).thenReturn(List.of(DR_A));

            List<OutMsg> out = service.handle(CLINIC, reply("confirm_yes"));

            assertThat(optionIds(out.get(0))).containsExactlyElementsOf(dateListIds());
            assertThat(savedState()).isEqualTo(State.AWAITING_DATE);
            assertThat(savedContext()).isEqualTo(rescheduleCtx(DR_A));
            verify(bookingService, never()).book(any(), any(), any(), any(), any());
            verify(bookingService, never()).reschedule(any(), any(), any(), any(), any(), any());
        }
    }

    // ------------------------------------------------------------------ my appointments / cancel

    @Nested
    class MyAppointments {

        private final AppointmentView appt = new AppointmentView(UUID.randomUUID(), "Dr A", tomorrow(),
                LocalTime.of(10, 0), LocalTime.of(11, 0), 2, "Expected ~10:10 AM");

        @Test
        void noUpcomingAppointments() {
            when(booking.upcomingForPatient(eq(CLINIC.id()), eq(PATIENT_ID), any())).thenReturn(List.of());

            List<OutMsg> out = service.handle(CLINIC, reply("myappts"));

            assertThat(optionIds(out.get(0))).containsExactly("book", "menu");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"my appointments", "meri appointment dikhao", "cancel"})
        void keywordsListUpcomingAppointments(String message) {
            when(booking.upcomingForPatient(eq(CLINIC.id()), eq(PATIENT_ID), any())).thenReturn(List.of(appt));

            List<OutMsg> out = service.handle(CLINIC, text(message));

            assertThat(optionIds(out.get(0))).containsExactly("appt_" + appt.id());
            verifyNoInteractions(handoff);
        }

        @Test
        void selectingAppointmentOffersCancel() {
            when(booking.findActiveAppointment(CLINIC.id(), PATIENT_ID, appt.id())).thenReturn(Optional.of(appt));

            List<OutMsg> out = service.handle(CLINIC, reply("appt_" + appt.id()));

            assertThat(optionIds(out.get(0))).containsExactly("cancelyes_" + appt.id(), "menu");
        }

        @Test
        void selectingInactiveAppointmentShowsMenu() {
            when(booking.findActiveAppointment(any(), any(), any())).thenReturn(Optional.empty());

            List<OutMsg> out = service.handle(CLINIC, reply("appt_" + appt.id()));

            assertThat(out).hasSize(2);
            assertThat(optionIds(out.get(1))).containsExactly("book", "myappts", "reception");
        }

        @Test
        void cancellingAppointment() {
            when(bookingService.cancel(CLINIC.id(), PATIENT_ID, appt.id())).thenReturn(true);

            List<OutMsg> out = service.handle(CLINIC, reply("cancelyes_" + appt.id()));

            assertThat(out).hasSize(2);
            assertThat(body(out.get(0))).contains("cancelled");
            assertThat(savedState()).isEqualTo(State.IDLE);
        }

        @Test
        void cancellingAlreadyInactiveAppointment() {
            when(bookingService.cancel(any(), any(), any())).thenReturn(false);

            List<OutMsg> out = service.handle(CLINIC, reply("cancelyes_not-a-uuid"));

            assertThat(body(out.get(0))).contains("no longer active");
            verify(bookingService, never()).cancel(any(), any(), any());
        }

        @Test
        void duplicateCancelTapGetsStaleReply() {
            // First tap cancels; the duplicate delivery finds nothing
            // cancellable and is answered as stale (seat guard is covered
            // against the database in BookingRepositoryCancelTests).
            when(bookingService.cancel(CLINIC.id(), PATIENT_ID, appt.id())).thenReturn(true, false);

            List<OutMsg> first = service.handle(CLINIC, reply("cancelyes_" + appt.id()));
            List<OutMsg> duplicate = service.handle(CLINIC, reply("cancelyes_" + appt.id()));

            assertThat(body(first.get(0))).contains("has been cancelled");
            assertThat(body(duplicate.get(0))).contains("no longer active").contains("No change was made");
            assertThat(optionIds(duplicate.get(1))).containsExactly("book", "myappts", "reception");
        }
    }

    @Test
    void stopRecordsOptOutAuditsAndConfirmsOnce() {
        when(directory.setOptedOutByPhone(eq(CLINIC.id()), eq(PHONE), eq(true), eq("STOP"), any()))
                .thenReturn(List.of(PATIENT_ID));

        List<OutMsg> out = service.handle(CLINIC, text("STOP"));

        assertThat(out).hasSize(1);
        assertThat(out.get(0).optOutExempt()).isTrue();
        assertThat(out.get(0).content().toString()).contains("unsubscribed");
        verify(directory).recordAudit(eq(CLINIC.id()), eq(null), eq(null), eq("PATIENT"),
                eq(com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository
                        .AuditEventType.PATIENT_OPT_OUT_CHANGED),
                eq(PATIENT_ID), eq("optedOut=true source=STOP"));
    }

    @Test
    void startOptsBackInWhenOptedOutAndIsMenuOtherwise() {
        when(directory.isOptedOut(CLINIC.id(), PHONE)).thenReturn(true);
        when(directory.setOptedOutByPhone(eq(CLINIC.id()), eq(PHONE), eq(false), eq("STOP"), any()))
                .thenReturn(List.of(PATIENT_ID));

        List<OutMsg> out = service.handle(CLINIC, text("start"));

        assertThat(out).hasSize(2);
        assertThat(out.get(0).content().toString()).contains("subscribed");
        verify(directory).setOptedOutByPhone(eq(CLINIC.id()), eq(PHONE), eq(false),
                eq("STOP"), any());
    }
}
