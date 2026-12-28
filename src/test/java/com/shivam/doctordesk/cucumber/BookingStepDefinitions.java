package com.shivam.doctordesk.cucumber;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.conversation.ConversationService;
import com.shivam.doctordesk.conversation.HandoffNotifier;
import com.shivam.doctordesk.conversation.State;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Taken;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.ChatSession;
import com.shivam.doctordesk.support.OutMsgs;
import com.shivam.doctordesk.support.TestJson;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.outbound.OutboundMessenger;
import com.shivam.doctordesk.whatsapp.outbound.WhatsAppClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cucumber steps wired to the real {@link ConversationService} and {@link BookingService}.
 *
 * <p>Persistence is replaced with stateful in-memory fakes that subclass the JDBC
 * repositories (constructed with a null JdbcClient; every method the conversation
 * flow calls is overridden). The fakes reproduce the SQL semantics that matter
 * here: wamid dedup, outbound idempotency keys, capacity-checked seat taking,
 * cancel-returns-seat, and session state/context persistence. The guarantees
 * that live in SQL itself (atomic UPDATE ... WHERE booked_count &lt; capacity,
 * UNIQUE constraints, FOR UPDATE row locking) are NOT proven by these tests;
 * they need DB integration tests against PostgreSQL.
 *
 * <p>Cucumber creates a fresh instance of this class per scenario, so all
 * fakes and seeded data are scenario-local.
 */
public class BookingStepDefinitions {

    private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    // ------------------------------------------------------------ in-memory fakes

    static final class FakeClinicRepository extends ClinicRepository {
        final List<Doctor> doctors = new ArrayList<>();

        FakeClinicRepository() {
            super(null);
        }

        @Override
        public List<Doctor> findActiveDoctors(UUID clinicId) {
            return List.copyOf(doctors);
        }

        @Override
        public Optional<Doctor> findDoctor(UUID clinicId, UUID doctorId) {
            return doctors.stream().filter(d -> d.id().equals(doctorId)).findFirst();
        }
    }

    static final class FakeBookingRepository extends BookingRepository {

        static final class Window {
            final UUID id = UUID.randomUUID();
            final UUID doctorId;
            final LocalDate date;
            final LocalTime start;
            final LocalTime end;
            int capacity;
            int booked;

            Window(UUID doctorId, LocalDate date, LocalTime start, LocalTime end, int capacity, int booked) {
                this.doctorId = doctorId;
                this.date = date;
                this.start = start;
                this.end = end;
                this.capacity = capacity;
                this.booked = booked;
            }

            SlotWindow view() {
                return new SlotWindow(id, doctorId, date, "W", start, end, capacity, booked);
            }
        }

        static final class Appointment {
            final UUID id;
            final UUID doctorId;
            final UUID patientId;
            final UUID windowId;
            final int queuePosition;
            final String note;
            String status = "BOOKED_EXPECTED";

            Appointment(UUID id, UUID doctorId, UUID patientId, UUID windowId, int queuePosition, String note) {
                this.id = id;
                this.doctorId = doctorId;
                this.patientId = patientId;
                this.windowId = windowId;
                this.queuePosition = queuePosition;
                this.note = note;
            }

            boolean active() {
                return status.equals("BOOKED_EXPECTED") || status.equals("CONFIRMED");
            }
        }

        final Map<UUID, Window> windows = new HashMap<>();
        final List<Appointment> appointments = new ArrayList<>();
        final Map<String, UUID> patientsByPhone = new HashMap<>();
        final FakeClinicRepository clinics;

        FakeBookingRepository(FakeClinicRepository clinics) {
            super(null);
            this.clinics = clinics;
        }

        Window addWindow(UUID doctorId, LocalDate date, LocalTime start, LocalTime end, int capacity, int booked) {
            Window w = new Window(doctorId, date, start, end, capacity, booked);
            windows.put(w.id, w);
            return w;
        }

        @Override
        public Patient resolvePatient(UUID clinicId, String phoneE164, String profileName) {
            return new Patient(upsertPatient(clinicId, phoneE164), "Test Patient", "PATIENT_CONFIRMED");
        }

        @Override
        public UUID upsertPatient(UUID clinicId, String phoneE164) {
            return patientsByPhone.computeIfAbsent(phoneE164, p -> UUID.randomUUID());
        }

        @Override
        public List<SlotWindow> findOpenWindows(UUID clinicId, UUID doctorId, LocalDate date) {
            return windows.values().stream()
                    .filter(w -> w.doctorId.equals(doctorId) && w.date.equals(date) && w.booked < w.capacity)
                    .sorted((a, b) -> a.start.compareTo(b.start))
                    .map(Window::view)
                    .toList();
        }

        @Override
        public List<LocalDate> findBookableDates(UUID clinicId, UUID doctorId,
                                                 LocalDate from, LocalDate to, LocalTime nowTime) {
            // Mirrors the SQL: a date counts only with a free-seat window, and
            // on `from` (today) only while a window has not ended yet.
            return windows.values().stream()
                    .filter(w -> w.doctorId.equals(doctorId) && w.booked < w.capacity
                            && !w.date.isBefore(from) && !w.date.isAfter(to)
                            && (w.date.isAfter(from) || w.end.isAfter(nowTime)))
                    .map(w -> w.date)
                    .distinct()
                    .sorted()
                    .toList();
        }

        @Override
        public Optional<SlotWindow> findWindow(UUID clinicId, UUID windowId) {
            Window w = windows.get(windowId);
            return w == null ? Optional.empty() : Optional.of(w.view());
        }

        /** Mirrors the atomic UPDATE: succeeds only while a seat is free. */
        @Override
        public Optional<Taken> takeSeat(UUID clinicId, UUID doctorId, UUID windowId) {
            Window w = windows.get(windowId);
            if (w == null || !w.doctorId.equals(doctorId) || w.booked >= w.capacity) {
                return Optional.empty();
            }
            w.booked++;
            return Optional.of(new Taken(w.booked, w.capacity, w.date, w.start, w.end));
        }

        @Override
        public boolean hasActiveAppointment(UUID patientId, UUID doctorId, LocalDate date) {
            return appointments.stream().anyMatch(a -> a.active()
                    && a.patientId.equals(patientId) && a.doctorId.equals(doctorId)
                    && windows.get(a.windowId).date.equals(date));
        }

        @Override
        public UUID insertAppointment(UUID clinicId, UUID doctorId, UUID patientId, UUID windowId,
                                      int queuePosition, String expectedNote,
                                      com.shivam.doctordesk.booking.AppointmentSource source) {
            Appointment a = new Appointment(UUID.randomUUID(), doctorId, patientId, windowId, queuePosition, expectedNote);
            appointments.add(a);
            return a.id;
        }

        @Override
        public List<AppointmentView> upcomingForPatient(UUID clinicId, UUID patientId, LocalDate today) {
            return appointments.stream()
                    .filter(a -> a.active() && a.patientId.equals(patientId)
                            && !windows.get(a.windowId).date.isBefore(today))
                    .map(this::view)
                    .toList();
        }

        @Override
        public Optional<AppointmentView> findActiveAppointment(UUID clinicId, UUID patientId, UUID appointmentId) {
            return appointments.stream()
                    .filter(a -> a.active() && a.patientId.equals(patientId) && a.id.equals(appointmentId))
                    .map(this::view)
                    .findFirst();
        }

        /** Mirrors the SQL cancel: only an active appointment returns its seat, exactly once. */
        @Override
        public boolean cancel(UUID clinicId, UUID patientId, UUID appointmentId) {
            for (Appointment a : appointments) {
                if (a.id.equals(appointmentId) && a.patientId.equals(patientId) && a.active()) {
                    a.status = "CANCELLED";
                    Window w = windows.get(a.windowId);
                    w.booked = Math.max(0, w.booked - 1);
                    return true;
                }
            }
            return false;
        }

        private AppointmentView view(Appointment a) {
            Window w = windows.get(a.windowId);
            String doctorName = clinics.doctors.stream()
                    .filter(d -> d.id().equals(a.doctorId)).map(Doctor::name).findFirst().orElse("Doctor");
            return new AppointmentView(a.id, doctorName, w.date, w.start, w.end, a.queuePosition, a.note);
        }
    }

    static final class FakeSessionRepository extends SessionRepository {
        private final UUID sessionId = UUID.randomUUID();
        String state = State.IDLE.name();
        String contextJson;
        OffsetDateTime updatedAt = OffsetDateTime.now();

        FakeSessionRepository() {
            super(null);
        }

        @Override
        public ChatSession lockOrCreate(UUID clinicId, String phone) {
            return new ChatSession(sessionId, state, contextJson, updatedAt);
        }

        @Override
        public void save(UUID id, String newState, String newContextJson) {
            state = newState;
            contextJson = newContextJson;
            updatedAt = OffsetDateTime.now();
        }

        @Override
        public void touchInbound(UUID id) {
            // Real repository updates last_inbound_at only; updated_at (timeout base) is unchanged.
        }

        void age(Duration d) {
            updatedAt = OffsetDateTime.now().minus(d);
        }
    }

    static final class FakeMessageLogRepository extends MessageLogRepository {
        final Set<String> inboundWamids = new HashSet<>();
        final Set<String> outboundKeys = new HashSet<>();

        FakeMessageLogRepository() {
            super(null);
        }

        @Override
        public boolean insertInbound(UUID clinicId, InboundMessage m) {
            return inboundWamids.add(m.wamid());
        }

        @Override
        public Optional<UUID> insertOutboundPending(UUID clinicId, UUID appointmentId, String toPhone,
                                                    String messageType, String idempotencyKey, String payloadJson) {
            return outboundKeys.add(clinicId + "|" + idempotencyKey)
                    ? Optional.of(UUID.randomUUID()) : Optional.empty();
        }

        @Override
        public void markSent(UUID id, String wamid) {
        }

        @Override
        public void markFailed(UUID id, String errorCode, String errorMessage) {
        }
    }

    static final class CountingHandoffNotifier extends HandoffNotifier {
        int requests;
        int episodesEnded;

        CountingHandoffNotifier() {
            // Issue #25: no DB/executor in cucumber; every method the flow
            // calls is overridden below, like the other fakes.
            super(null, null, java.time.Clock.systemUTC(), Runnable::run);
        }

        @Override
        public Optional<UUID> requested(HandoffRequest request) {
            requests++;
            return Optional.of(UUID.randomUUID());
        }

        @Override
        public void episodeEnded(Clinic clinic, String patientPhone, String closeReason) {
            episodesEnded++;
        }

        @Override
        public void patientMessagedDuringHandoff(Clinic clinic, String patientPhone) {
            // Repeat messages during handoff never re-notify (issue #25).
        }
    }

    static final class FakeWhatsAppClient extends WhatsAppClient {
        int calls;

        FakeWhatsAppClient(JsonSupport json) {
            super("test-token", "http://localhost", json);
        }

        @Override
        public SendResult send(String phoneNumberId, String jsonBody) {
            calls++;
            return new SendResult(true, "wamid.out." + calls, null, null);
        }
    }


    /** Opt-out directory fake: nobody is opted out in cucumber scenarios. */
    private static com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository fakeDirectory() {
        return new com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository(null) {
            @Override
            public boolean isOptedOut(UUID clinicId, String phoneE164) {
                return false;
            }

            @Override
            public java.util.List<UUID> setOptedOutByPhone(UUID clinicId, String phoneE164,
                                                           boolean optedOut, String source,
                                                           java.time.Instant at) {
                return java.util.List.of();
            }
        };
    }

    // ------------------------------------------------------------ scenario state

    private final FakeClinicRepository clinics = new FakeClinicRepository();
    private final FakeBookingRepository booking = new FakeBookingRepository(clinics);
    private final FakeSessionRepository sessions = new FakeSessionRepository();
    private final FakeMessageLogRepository messageLog = new FakeMessageLogRepository();
    private final CountingHandoffNotifier handoff = new CountingHandoffNotifier();
    private final JsonSupport json = TestJson.support();
    private final ConversationService service = new ConversationService(
            clinics, booking, sessions, messageLog, new BookingService(booking, new com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository(null) {
                @Override public int recordPatientResponse(UUID c, UUID a, EventType t) { return 0; }
            }), handoff, fakeDirectory(), json);

    private Clinic clinic;
    private String patientPhone = "+919999999999";
    private int wamidSeq;
    private List<OutMsg> lastOut = List.of();
    private final List<OutMsg> allOut = new ArrayList<>();
    private InboundMessage lastInbound;
    private String lastReplyIdSent;
    private FakeWhatsAppClient whatsAppClient;

    // ------------------------------------------------------------ helpers

    private LocalDate today() {
        return LocalDate.now(ZONE);
    }

    private LocalDate tomorrow() {
        return today().plusDays(1);
    }

    private Doctor doctor(String name) {
        return clinics.doctors.stream().filter(d -> d.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("No seeded doctor " + name));
    }

    /** Seed a 10:00-11:00 window (capacity 4) for every bookable day; today's window stays open all day. */
    private void seedWindows(Doctor doctor) {
        for (int i = 0; i < 7; i++) {
            LocalDate date = today().plusDays(i);
            if (i == 0) {
                booking.addWindow(doctor.id(), date, LocalTime.of(0, 0), LocalTime.of(23, 59), 4, 0);
            } else {
                booking.addWindow(doctor.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), 4, 0);
            }
        }
    }

    private FakeBookingRepository.Window windowOn(Doctor doctor, LocalDate date, LocalTime start) {
        return booking.windows.values().stream()
                .filter(w -> w.doctorId.equals(doctor.id()) && w.date.equals(date) && w.start.equals(start))
                .findFirst().orElseThrow(() -> new AssertionError("No window " + date + " " + start));
    }

    private void deliver(InboundMessage in) {
        lastInbound = in;
        lastReplyIdSent = in.replyId();
        lastOut = service.handle(clinic, in);
        allOut.addAll(lastOut);
    }

    private void patientSends(String text) {
        patientSends(text, "wamid." + (++wamidSeq));
    }

    private void patientSends(String text, String wamid) {
        deliver(new InboundMessage(wamid, patientPhone, Kind.TEXT, text, null, "TEXT"));
    }

    private void patientTaps(String replyId) {
        deliver(new InboundMessage("wamid." + (++wamidSeq), patientPhone, Kind.REPLY, "title", replyId, "INTERACTIVE"));
    }

    private List<String> lastOptionIds() {
        return OutMsgs.allOptionIds(lastOut);
    }

    private String lastBodies() {
        return String.join("\n", lastOut.stream().map(OutMsgs::body).toList());
    }

    private long confirmationsSent() {
        return allOut.stream().map(OutMsgs::body).filter(b -> b.contains("Appointment booked")).count();
    }

    private FakeBookingRepository.Appointment onlyAppointment() {
        assertThat(booking.appointments).hasSize(1);
        return booking.appointments.get(0);
    }

    /** Drive the real flow: book -> (doctor if asked) -> tomorrow, landing on AWAITING_WINDOW. */
    private void driveToWindowStep(String doctorName) {
        patientTaps("book");
        if (sessions.state.equals(State.AWAITING_DOCTOR.name())) {
            patientTaps("doc_" + doctor(doctorName).id());
        }
        patientTaps("date_" + tomorrow());
        assertThat(sessions.state).isEqualTo(State.AWAITING_WINDOW.name());
    }

    private UUID seedActiveAppointment(String doctorName) {
        Doctor doctor = doctor(doctorName);
        FakeBookingRepository.Window w = windowOn(doctor, tomorrow(), LocalTime.of(10, 0));
        UUID patientId = booking.upsertPatient(clinic.id(), patientPhone);
        w.booked++;
        return booking.insertAppointment(clinic.id(), doctor.id(), patientId, w.id, w.booked, "Expected ~10:00 AM");
    }

    // ------------------------------------------------------------ Given

    @Given("a clinic {string} with WhatsApp number id {string}")
    public void aClinic(String name, String phoneNumberId) {
        clinic = new Clinic(UUID.randomUUID(), name, phoneNumberId, "+91 80 0000 0000", ZONE, 15);
    }

    @Given("the clinic has doctors {string} and {string}")
    public void clinicHasDoctors(String first, String second) {
        clinics.doctors.clear();
        for (String name : List.of(first, second)) {
            Doctor d = new Doctor(UUID.randomUUID(), name, "General");
            clinics.doctors.add(d);
            seedWindows(d);
        }
    }

    @Given("the clinic has only one doctor {string}")
    public void clinicHasOneDoctor(String name) {
        clinics.doctors.clear();
        Doctor d = new Doctor(UUID.randomUUID(), name, "General");
        clinics.doctors.add(d);
        seedWindows(d);
    }

    @And("tomorrow has a window {string} with capacity {int} and {int} booked")
    public void tomorrowWindow(String label, int capacity, int booked) {
        FakeBookingRepository.Window w = windowOn(clinics.doctors.get(0), tomorrow(), LocalTime.of(10, 0));
        w.capacity = capacity;
        w.booked = booked;
    }

    @Given("tomorrow window {string} is full")
    public void tomorrowWindowFull(String label) {
        Doctor doctor = clinics.doctors.get(0);
        FakeBookingRepository.Window w = windowOn(doctor, tomorrow(), LocalTime.of(10, 0));
        w.booked = w.capacity;
        booking.addWindow(doctor.id(), tomorrow(), LocalTime.of(12, 0), LocalTime.of(13, 0), 4, 0);
    }

    @And("a patient with phone {string} and no active appointment")
    public void patientNoAppointment(String phone) {
        patientPhone = phone;
    }

    @And("a patient with phone {string}")
    public void patient(String phone) {
        patientPhone = phone;
    }

    @Given("the patient has no active appointment")
    public void patientHasNoActiveAppointment() {
        assertThat(booking.appointments).isEmpty();
    }

    @Given("the patient already has an active appointment with {string} tomorrow")
    public void patientAlreadyBooked(String doctorName) {
        seedActiveAppointment(doctorName);
    }

    @And("the patient has selected doctor {string} and tomorrow")
    public void patientSelectedDoctorAndTomorrow(String doctorName) {
        driveToWindowStep(doctorName);
    }

    @Given("the patient is in state {string}")
    public void patientInState(String state) {
        switch (State.valueOf(state)) {
            case AWAITING_DATE -> {
                patientTaps("book");
                if (sessions.state.equals(State.AWAITING_DOCTOR.name())) {
                    patientTaps("doc_" + clinics.doctors.get(0).id());
                }
            }
            case AWAITING_WINDOW -> driveToWindowStep(clinics.doctors.get(0).name());
            case HUMAN_HANDOFF -> patientSends("reception");
            default -> throw new IllegalArgumentException("Unsupported setup state " + state);
        }
        assertThat(sessions.state).isEqualTo(state);
    }

    @And("{int} hours have passed since handoff started")
    public void hoursPassedSinceHandoff(int hours) {
        sessions.age(Duration.ofHours(hours));
    }

    @And("{int} minutes have passed since the last inbound message")
    public void minutesPassed(int minutes) {
        sessions.age(Duration.ofMinutes(minutes));
    }

    @Given("the patient has confirmed a booking for tomorrow window {string}")
    public void patientConfirmedBooking(String label) {
        driveToWindowStep(clinics.doctors.get(0).name());
        patientTaps("win_" + windowOn(clinics.doctors.get(0), tomorrow(), LocalTime.of(10, 0)).id);
        patientTaps("confirm_yes");
        assertThat(confirmationsSent()).isEqualTo(1);
    }

    @Given("an outbound message exists with idempotency key {string} and status {string}")
    public void outboundExists(String key, String status) {
        messageLog.outboundKeys.add(clinic.id() + "|" + key);
    }

    // ------------------------------------------------------------ When

    @When("the patient sends {string}")
    public void patientSendsText(String text) {
        patientSends(text);
    }

    @When("the patient sends {string} with wamid {string}")
    public void patientSendsWithWamid(String text, String wamid) {
        patientSends(text, wamid);
    }

    @And("the same message is delivered again with wamid {string}")
    public void sameMessageAgain(String wamid) {
        deliver(new InboundMessage(wamid, patientPhone, Kind.TEXT, lastInbound.text(), null, "TEXT"));
    }

    @When("the same confirmation webhook is delivered again with the same wamid")
    public void sameConfirmationAgain() {
        deliver(lastInbound);
    }

    @When("the patient taps {string}")
    public void patientTapsButton(String replyId) {
        patientTaps(replyId);
    }

    @When("the patient selects doctor {string}")
    public void selectsDoctor(String doctorName) {
        patientTaps("doc_" + doctor(doctorName).id());
    }

    @When("the patient selects tomorrow from the date list")
    public void selectsTomorrow() {
        patientTaps("date_" + tomorrow());
    }

    @When("the patient selects window {string}")
    public void selectsWindow(String label) {
        patientTaps("win_" + windowOn(clinics.doctors.get(0), tomorrow(), LocalTime.of(10, 0)).id);
    }

    @When("the patient selects window {string} and confirms")
    public void selectsWindowAndConfirms(String label) {
        selectsWindow(label);
        patientTaps("confirm_yes");
    }

    @When("the patient confirms the booking")
    public void confirmsBooking() {
        patientTaps("confirm_yes");
    }

    @When("the patient taps an unknown or stale window id")
    public void tapsStaleWindow() {
        patientTaps("win_" + UUID.randomUUID());
    }

    @And("the patient confirms cancellation for that appointment")
    public void confirmsCancellation() {
        patientTaps("cancelyes_" + onlyAppointment().id);
    }

    @And("the patient confirms cancellation for that appointment again")
    public void confirmsCancellationAgain() {
        confirmsCancellation();
    }

    @When("the patient taps the cancel button for that appointment")
    public void tapsCancelButton() {
        confirmsCancellation();
    }

    @When("the patient sends an image message")
    public void sendsImage() {
        deliver(new InboundMessage("wamid." + (++wamidSeq), patientPhone, Kind.UNSUPPORTED, null, null, "IMAGE"));
    }

    @When("the patient sends an emergency keyword message")
    public void sendsEmergency() {
        patientSends("I have chest pain");
    }

    @When("the patient sends a date in the past")
    public void sendsPastDate() {
        patientSends(today().minusDays(1).format(DateTimeFormatter.ofPattern("dd/MM/yyyy")));
    }

    @When("outbound sending is retried for inbound wamid {string}")
    public void outboundRetried(String wamid) {
        whatsAppClient = new FakeWhatsAppClient(json);
        OutboundMessenger messenger = new OutboundMessenger(whatsAppClient, messageLog, fakeDirectory(), json);
        messenger.send(clinic, patientPhone, wamid + ":0", MessageFactory.text("Hello"));
    }

    // ------------------------------------------------------------ Then

    @Then("the conversation state is {string}")
    public void stateIs(String expected) {
        assertThat(sessions.state).isEqualTo(expected);
    }

    @Then("the conversation state is not {string}")
    public void stateIsNot(String unexpected) {
        assertThat(sessions.state).isNotEqualTo(unexpected);
    }

    @Then("the bot replies with the main menu")
    public void repliesMainMenu() {
        assertThat(lastOptionIds()).containsExactly("book", "myappts", "reception");
    }

    @Then("the bot replies with a doctor list")
    public void repliesDoctorList() {
        assertThat(lastBodies()).contains("Which doctor");
        assertThat(lastOptionIds()).containsExactly(
                "doc_" + clinics.doctors.get(0).id(), "doc_" + clinics.doctors.get(1).id());
    }

    @Then("the bot does not ask to choose a doctor")
    public void doesNotAskDoctor() {
        assertThat(lastBodies()).doesNotContain("Which doctor");
        assertThat(lastOptionIds()).noneMatch(id -> id.startsWith("doc_"));
    }

    @And("the bot replies with a date list for today plus 6 days")
    public void repliesDateList() {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            expected.add("date_" + today().plusDays(i));
        }
        expected.add("menu");
        assertThat(lastOptionIds()).containsExactlyElementsOf(expected);
    }

    @Then("the bot replies with available windows")
    public void repliesWindows() {
        assertThat(lastBodies()).contains("Choose your time window");
        assertThat(lastOptionIds()).isNotEmpty().allMatch(id -> id.startsWith("win_"));
    }

    @Then("the bot asks to confirm the booking")
    public void asksConfirm() {
        assertThat(lastBodies()).contains("Please confirm");
        assertThat(lastOptionIds()).containsExactly("confirm_yes", "confirm_change", "menu");
    }

    @Then("an appointment is created with status {string}")
    public void appointmentCreated(String status) {
        assertThat(onlyAppointment().status).isEqualTo(status);
    }

    @And("the window booked count is {int}")
    public void windowBookedCount(int expected) {
        assertThat(windowOn(clinics.doctors.get(0), tomorrow(), LocalTime.of(10, 0)).booked).isEqualTo(expected);
    }

    @And("the window booked count is unchanged")
    public void windowBookedCountUnchanged() {
        windowBookedCount(1);
    }

    @And("the patient receives a booking confirmation with queue position {int}")
    public void receivesConfirmation(int queuePosition) {
        assertThat(lastBodies()).contains("Appointment booked").contains("Queue number: " + queuePosition);
    }

    @Then("no appointment is created")
    public void noAppointmentCreated() {
        assertThat(booking.appointments).isEmpty();
    }

    @Then("no second appointment is created")
    public void noSecondAppointment() {
        assertThat(booking.appointments).hasSize(1);
    }

    @And("the patient is told the window is full")
    public void toldWindowFull() {
        assertThat(lastBodies()).contains("now full");
    }

    @And("the patient is offered other windows or dates")
    public void offeredOtherWindows() {
        assertThat(lastOptionIds()).anyMatch(id -> id.startsWith("win_") || id.startsWith("date_"));
    }

    @And("the patient is told they already have an appointment that day")
    public void toldAlreadyBooked() {
        assertThat(lastBodies()).contains("already have an appointment");
    }

    @Then("the bot re-prompts window selection")
    public void repromptsWindow() {
        assertThat(lastBodies()).contains("Please choose one of the options").contains("Choose your time window");
    }

    @Then("the selected date is {int} day\\(s) from today")
    public void selectedDateOffset(int offset) {
        assertThat(sessions.contextJson).contains(today().plusDays(offset).toString());
    }

    @Then("the bot asks for the date again")
    public void asksDateAgain() {
        assertThat(lastBodies()).contains("couldn't read that date");
        assertThat(lastOptionIds()).anyMatch(id -> id.startsWith("date_"));
    }

    @And("the conversation is not handed off to a human")
    public void notHandedOff() {
        assertThat(sessions.state).isNotEqualTo(State.HUMAN_HANDOFF.name());
        assertThat(handoff.requests).isZero();
    }

    @Then("the bot asks for a valid upcoming date")
    public void asksValidDate() {
        assertThat(lastBodies()).contains("Appointments can be booked from");
    }

    @Then("the bot lists the appointment with doctor, date and window")
    public void listsAppointment() {
        assertThat(lastBodies()).contains("Your upcoming appointments");
        assertThat(lastOptionIds()).containsExactly("appt_" + onlyAppointment().id);
    }

    @And("the bot offers a cancel option for that appointment")
    public void offersCancelOption() {
        patientTaps("appt_" + onlyAppointment().id);
        assertThat(lastOptionIds()).contains("cancelyes_" + onlyAppointment().id);
    }

    @Then("the bot says there are no upcoming appointments")
    public void saysNoAppointments() {
        assertThat(lastBodies()).contains("no upcoming appointments");
    }

    @And("the bot offers to start a booking")
    public void offersBooking() {
        assertThat(lastOptionIds()).contains("book");
    }

    @Then("the appointment status is {string}")
    public void appointmentStatus(String status) {
        assertThat(onlyAppointment().status).isEqualTo(status);
    }

    @And("the patient receives a cancellation confirmation")
    public void receivesCancellation() {
        assertThat(allOut.stream().map(OutMsgs::body)).anyMatch(b -> b.contains("has been cancelled"));
    }

    @Then("the inbound command id starts with {string}")
    public void inboundIdStartsWith(String prefix) {
        assertThat(lastReplyIdSent).startsWith(prefix);
    }

    @And("no error is shown to the patient")
    public void noErrorShown() {
        assertThat(lastBodies()).contains("no longer active");
        assertThat(lastOptionIds()).contains("book", "myappts", "reception");
    }

    @And("the patient is told reception will reply")
    public void toldReceptionWillReply() {
        assertThat(lastBodies()).contains("sent to the reception");
        assertThat(handoff.requests).isGreaterThanOrEqualTo(1);
    }

    @And("the bot gives no medical advice")
    public void noMedicalAdvice() {
        assertThat(lastBodies().toLowerCase())
                .doesNotContain("take paracetamol").doesNotContain("you should take").doesNotContain("diagnos");
    }

    @Then("the bot sends no reply")
    public void sendsNoReply() {
        assertThat(lastOut).isEmpty();
    }

    @Then("the bot replies telling the patient to call emergency services")
    public void repliesEmergency() {
        assertThat(lastBodies()).contains("112").contains("not an emergency service");
    }

    @And("no booking flow is started")
    public void noBookingFlow() {
        assertThat(sessions.state).isEqualTo(State.IDLE.name());
        assertThat(booking.appointments).isEmpty();
    }

    @Then("the booking flow starts again from the beginning")
    public void bookingFlowRestarts() {
        assertThat(sessions.state).isEqualTo(State.IDLE.name());
        repliesMainMenu();
    }

    @Then("only one appointment exists for the patient")
    public void onlyOneAppointment() {
        assertThat(booking.appointments).hasSize(1);
    }

    @And("only one booking confirmation message is sent")
    public void onlyOneConfirmation() {
        assertThat(confirmationsSent()).isEqualTo(1);
        assertThat(lastOut).isEmpty();
    }

    @Then("the bot sends the menu reply only once")
    public void menuSentOnce() {
        long menus = allOut.stream().map(OutMsgs::body).filter(b -> b.contains("How can I help")).count();
        assertThat(menus).isEqualTo(1);
        assertThat(lastOut).isEmpty();
    }

    @Then("no second Graph API call is made for index 0")
    public void noSecondGraphCall() {
        assertThat(whatsAppClient.calls).isZero();
    }
}
