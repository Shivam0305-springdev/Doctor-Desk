package com.shivam.doctordesk.cucumber;

// SKELETON — not yet runnable against the real codebase.
// Wiring TODOs are marked. Do not claim these tests pass until
// the TODOs are replaced with real ConversationService calls
// and `./mvnw test -Dtest=CucumberTest` is green.
//
// Intended placement in repo:
//   src/test/java/com/shivam/doctordesk/cucumber/BookingStepDefinitions.java
//   src/test/resources/features/*.feature

import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Step definitions wired conceptually to ConversationService.
 *
 * Design: drive the state machine through its public entry point
 * (the same method WebhookProcessor calls after parsing), with:
 *  - FakeOutboundMessenger capturing every reply instead of Graph API
 *  - in-memory / H2-backed repositories (existing test profile uses H2)
 *  - a mutable Clock so 30-min reset and 12-h handoff timeout are testable
 *    (requires ConversationService to accept a Clock — check current code;
 *     if it uses Instant.now() directly, that is a small refactor first)
 */
public class BookingStepDefinitions {

    // ---- Fakes / test doubles (skeleton) ----

    /** Captures outbound WhatsApp messages instead of calling Meta. */
    static class FakeOutboundMessenger {
        record Sent(String toPhone, String kind, String body, String idempotencyKey) {}
        final List<Sent> sent = new ArrayList<>();
        void record(String to, String kind, String body, String key) {
            // Mirror production idempotency: skip existing key.
            if (sent.stream().anyMatch(s -> s.idempotencyKey().equals(key))) return;
            sent.add(new Sent(to, kind, body, key));
        }
        long countContaining(String fragment) {
            return sent.stream().filter(s -> s.body().contains(fragment)).count();
        }
        void clear() { sent.clear(); }
    }

    /** Mutable clock for timeout scenarios. */
    static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-25T04:30:00Z"); // 10:00 IST
        void advance(Duration d) { now = now.plus(d); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneId.of("Asia/Kolkata"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private final FakeOutboundMessenger outbound = new FakeOutboundMessenger();
    private final MutableClock clock = new MutableClock();

    // TODO: inject real beans via cucumber-spring (@CucumberContextConfiguration)
    // or construct manually with fake repositories:
    // private ConversationService conversation;
    // private BookingService booking;
    // private SessionRepository sessions; private BookingRepository bookings;

    private String clinicId;
    private String patientPhone;
    private String lastWamid;
    private int wamidSeq = 0;

    private String nextWamid() { return "wamid.test." + (++wamidSeq); }

    /** Single entry point every "patient sends" step funnels through. */
    private void patientSends(String text) {
        patientSends(text, nextWamid());
    }

    private void patientSends(String text, String wamid) {
        lastWamid = wamid;
        // TODO: build InboundMessage(clinic phone_number_id, patientPhone,
        //       type=text, body=text, wamid=wamid) and call
        //       conversation.handle(inbound)  // exact method name TBD from code
        throw new UnsupportedOperationException("Skeleton: wire to ConversationService");
    }

    private void patientTaps(String interactiveId) {
        // TODO: build InboundMessage type=interactive, id=interactiveId
        // (ids drive logic, not titles) and call conversation.handle(...)
        throw new UnsupportedOperationException("Skeleton: wire to ConversationService");
    }

    private String currentState() {
        // TODO: sessions.find(clinicId, patientPhone).state().name()
        throw new UnsupportedOperationException("Skeleton: read session state");
    }

    // ---- Background / Given ----

    @Given("a clinic {string} with WhatsApp number id {string}")
    public void aClinic(String name, String phoneNumberId) {
        // TODO: seed t_clinic_master (or fake ClinicRepository)
    }

    @Given("the clinic has doctors {string} and {string}")
    public void clinicHasDoctors(String d1, String d2) {
        // TODO: seed t_doctor_master x2
    }

    @Given("the clinic has only one doctor {string}")
    public void clinicHasOneDoctor(String doctor) {
        // TODO: seed exactly one doctor -> doctor step must be skipped
    }

    @Given("tomorrow has a window {string} with capacity {int} and {int} booked")
    public void tomorrowWindow(String window, int capacity, int booked) {
        // TODO: seed t_slot_windows for clock.today()+1
    }

    @Given("tomorrow window {string} is full")
    public void tomorrowWindowFull(String window) {
        // TODO: seed window with booked_count = capacity
    }

    @Given("a patient with phone {string} and no active appointment")
    public void patientNoAppointment(String phone) {
        this.patientPhone = phone;
    }

    @Given("a patient with phone {string}")
    public void patient(String phone) {
        this.patientPhone = phone;
    }

    @Given("the patient has no active appointment")
    public void patientHasNoActiveAppointment() {
        // TODO: assert/clear appointments for patient
    }

    @Given("the patient already has an active appointment with {string} tomorrow")
    public void patientAlreadyBooked(String doctor) {
        // TODO: insert t_appointment_master BOOKED_EXPECTED + take seat
    }

    @Given("the patient has selected doctor {string} and tomorrow")
    public void patientSelectedDoctorAndTomorrow(String doctor) {
        patientSends("menu");
        patientTaps("doctor_<id-for-" + doctor + ">"); // TODO real id scheme
        // TODO: tap tomorrow date id
    }

    @Given("the patient is in state {string}")
    public void patientInState(String state) {
        // TODO: drive flow or seed t_chat_sessions directly.
        // Prefer driving the flow; seeding hides transition bugs.
        assertEquals(state, currentState());
    }

    @Given("the conversation state is {string}")
    public void conversationStateIs(String state) {
        patientInState(state);
    }

    @Given("{int} hours have passed since handoff started")
    public void hoursPassedSinceHandoff(int hours) {
        clock.advance(Duration.ofHours(hours));
    }

    @Given("{int} minutes have passed since the last inbound message")
    public void minutesPassed(int minutes) {
        clock.advance(Duration.ofMinutes(minutes));
    }

    @Given("the patient has confirmed a booking for tomorrow window {string}")
    public void patientConfirmedBooking(String window) {
        // TODO: full happy path; remember confirmation wamid in lastWamid
    }

    @Given("an outbound message exists with idempotency key {string} and status {string}")
    public void outboundExists(String key, String status) {
        outbound.record(patientPhone, "text", "(seeded)", key);
    }

    // ---- When ----

    @When("the patient sends {string}")
    public void patientSendsText(String text) {
        patientSends(text);
    }

    @When("the patient sends {string} with wamid {string}")
    public void patientSendsWithWamid(String text, String wamid) {
        patientSends(text, wamid);
    }

    @When("the same message is delivered again with wamid {string}")
    public void sameMessageAgain(String wamid) {
        // TODO: redeliver identical inbound; dedup must early-return
        patientSends("(redelivery)", wamid);
    }

    @When("the same confirmation webhook is delivered again with the same wamid")
    public void sameConfirmationAgain() {
        patientSends("(redelivery)", lastWamid);
    }

    @When("the patient selects doctor {string}")
    public void selectsDoctor(String doctor) {
        patientTaps("doctor_<id>"); // TODO real id scheme from MessageFactory
    }

    @When("the patient selects tomorrow from the date list")
    public void selectsTomorrow() {
        patientTaps("date_<tomorrow-iso>"); // TODO real id scheme
    }

    @When("the patient selects window {string}")
    public void selectsWindow(String window) {
        patientTaps("window_<id>"); // TODO real id scheme
    }

    @When("the patient selects window {string} and confirms")
    public void selectsWindowAndConfirms(String window) {
        selectsWindow(window);
        confirmsBooking();
    }

    @When("the patient confirms the booking")
    public void confirmsBooking() {
        patientTaps("confirm_<id>"); // TODO real id scheme
    }

    @When("the patient taps an unknown or stale window id")
    public void tapsStaleWindow() {
        patientTaps("window_does-not-exist");
    }

    @When("the patient confirms cancellation for that appointment")
    public void confirmsCancellation() {
        // TODO: tap "cancelyes_<appointmentId>"
        patientTaps("cancelyes_<appointment-id>");
    }

    @When("the patient confirms cancellation for that appointment again")
    public void confirmsCancellationAgain() {
        confirmsCancellation();
    }

    @When("the patient taps the cancel button for that appointment")
    public void tapsCancelButton() {
        confirmsCancellation();
    }

    @When("the patient sends an image message")
    public void sendsImage() {
        // TODO: InboundMessage type=image -> HUMAN_HANDOFF
        throw new UnsupportedOperationException("Skeleton");
    }

    @When("the patient sends an emergency keyword message")
    public void sendsEmergency() {
        // TODO: use a keyword from the real emergency list in code;
        // do not invent one here — copy from ConversationService/Replies.
        patientSends("<emergency-keyword-from-code>");
    }

    @When("the patient sends a date in the past")
    public void sendsPastDate() {
        patientSends("01/01"); // TODO: compute past date from clock
    }

    @When("outbound sending is retried for inbound wamid {string}")
    public void outboundRetried(String wamid) {
        // TODO: call OutboundMessenger retry path; fake must skip key wamid:0
        outbound.record(patientPhone, "text", "(retry)", wamid + ":0");
    }

    // ---- Then ----

    @Then("the conversation state is {string}")
    public void stateIs(String expected) {
        assertEquals(expected, currentState());
    }

    @Then("the conversation state is not {string}")
    public void stateIsNot(String unexpected) {
        assertFalse(unexpected.equals(currentState()));
    }

    @Then("the bot replies with a doctor list")
    public void repliesDoctorList() {
        assertTrue(outbound.countContaining("doctor") > 0); // TODO assert list payload
    }

    @Then("the bot does not ask to choose a doctor")
    public void doesNotAskDoctor() {
        assertEquals(0, outbound.countContaining("choose a doctor")); // TODO real copy
    }

    @Then("the bot replies with a date list for today plus 6 days")
    public void repliesDateList() {
        // TODO: assert 7 date rows (today..today+6), <=10 list-row limit
    }

    @Then("the bot replies with available windows")
    public void repliesWindows() {
        // TODO: assert window rows present
    }

    @Then("the bot asks to confirm the booking")
    public void asksConfirm() {
        // TODO: assert confirm buttons present (<=3 buttons, <=20-char titles)
    }

    @Then("an appointment is created with status {string}")
    public void appointmentCreated(String status) {
        // TODO: query t_appointment_master / fake repository
    }

    @Then("no appointment is created")
    public void noAppointment() {
        // TODO: assert zero appointments for patient
    }

    @Then("no second appointment is created")
    public void noSecondAppointment() {
        // TODO: assert exactly one active appointment
    }

    @Then("only one appointment exists for the patient")
    public void onlyOneAppointment() {
        noSecondAppointment();
    }

    @Then("the window booked count is {int}")
    public void windowBookedCount(int expected) {
        // TODO: read t_slot_windows.booked_count
    }

    @Then("the window booked count is unchanged")
    public void windowBookedCountUnchanged() {
        // TODO: compare with count captured in Given
    }

    @Then("the patient receives a booking confirmation with queue position {int}")
    public void receivesConfirmation(int queuePosition) {
        assertTrue(outbound.countContaining("queue") > 0); // TODO real copy + position
    }

    @Then("only one booking confirmation message is sent")
    public void onlyOneConfirmation() {
        assertEquals(1, outbound.countContaining("confirmed")); // TODO real copy
    }

    @Then("the bot sends the menu reply only once")
    public void menuOnlyOnce() {
        assertEquals(1, outbound.sent.size());
    }

    @Then("no second Graph API call is made for index {int}")
    public void noSecondGraphCall(int index) {
        assertEquals(1, outbound.sent.size());
    }

    @Then("the patient is told the window is full")
    public void toldWindowFull() {
        assertTrue(outbound.countContaining("full") > 0); // TODO real copy
    }

    @Then("the patient is offered other windows or dates")
    public void offeredAlternatives() {
        // TODO
    }

    @Then("the patient is told they already have an appointment that day")
    public void toldAlreadyBooked() {
        // TODO: assert AlreadyBooked reply copy
    }

    @Then("the bot re-prompts window selection")
    public void repromptsWindow() {
        repliesWindows();
    }

    @Then("the selected date is {int} day(s) from today")
    public void selectedDateOffset(int offset) {
        // TODO: read SessionContext selected date vs clock
    }

    @Then("the bot asks for the date again")
    public void asksDateAgain() {
        // TODO
    }

    @Then("the bot asks for a valid upcoming date")
    public void asksValidDate() {
        // TODO
    }

    @Then("the conversation is not handed off to a human")
    public void notHandedOff() {
        stateIsNot("HUMAN_HANDOFF");
    }

    @Then("the bot lists the appointment with doctor, date and window")
    public void listsAppointment() {
        // TODO
    }

    @Then("the bot offers a cancel option for that appointment")
    public void offersCancel() {
        // TODO: assert cancelyes_<id> button present
    }

    @Then("the bot says there are no upcoming appointments")
    public void saysNoAppointments() {
        // TODO
    }

    @Then("the bot offers to start a booking")
    public void offersBooking() {
        // TODO
    }

    @Then("the appointment status is {string}")
    public void appointmentStatus(String status) {
        // TODO
    }

    @Then("the patient receives a cancellation confirmation")
    public void receivesCancellation() {
        // TODO
    }

    @Then("the inbound command id starts with {string}")
    public void commandIdStartsWith(String prefix) {
        assertTrue(prefix.equals("cancelyes_"));
        // TODO: capture actual tapped id
    }

    @Then("no error is shown to the patient")
    public void noErrorShown() {
        // TODO: assert no error/failure copy in outbound
    }

    @Then("the patient is told reception will reply")
    public void toldReceptionWillReply() {
        // TODO: assert handoff copy from Replies
    }

    @Then("the bot gives no medical advice")
    public void noMedicalAdvice() {
        // TODO: assert no diagnosis/medication copy; keep a denylist
    }

    @Then("the bot sends no reply")
    public void sendsNoReply() {
        assertTrue(outbound.sent.isEmpty());
    }

    @Then("the bot replies with the main menu")
    public void repliesMainMenu() {
        // TODO
    }

    @Then("the bot replies telling the patient to call emergency services")
    public void repliesEmergency() {
        assertTrue(outbound.countContaining("emergency") > 0); // TODO real copy
    }

    @Then("no booking flow is started")
    public void noBookingStarted() {
        stateIsNot("AWAITING_DOCTOR");
        stateIsNot("AWAITING_DATE");
    }

    @Then("the booking flow starts again from the beginning")
    public void flowRestarts() {
        // TODO: state back to first step for this clinic shape
    }

    @And("the patient has selected doctor {string} and tomorrow")
    public void andSelected(String doctor) {
        patientSelectedDoctorAndTomorrow(doctor);
    }
}
