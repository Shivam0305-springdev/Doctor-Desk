package com.shivam.doctordesk.conversation;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.common.Fmt;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory.Btn;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory.Row;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;

/**
 * All patient-facing message text is defined here. Change copy in this file only.
 * Button and row IDs (book, myappts, doc_, win_, etc.) must match ConversationService routing.
 */
final class Replies {

    private static final String BACK_HINT = "\n(Type 'menu' to return)";
    private static final String DATE_EXAMPLE = "25/12";

    private Replies() {
    }

    static OutMsg menu(Clinic c) { return menu(c, null); }

    static OutMsg menu(Clinic c, String patientName) {
        String first = patientName == null || patientName.isBlank() ? null : patientName.strip().split("\\s+")[0];
        return MessageFactory.buttons(
                "Hello" + (first == null ? "" : " " + first) + "! 🙏 " + c.name() + " welcomes you.\nHow can I help?",
                List.of(new Btn("book", "Book appointment"),
                        new Btn("myappts", "My appointments"),
                        new Btn("reception", "Talk to reception")));
    }

    static OutMsg nameConfirm(String name) {
        return MessageFactory.buttons("Should I book this under " + name + "?",
                List.of(new Btn("name_yes", "Yes"), new Btn("name_change", "Change name"),
                        new Btn("menu", "Main menu")));
    }

    static OutMsg nameAsk() {
        return MessageFactory.text("What name should I book this appointment under? Please type the patient's full name.");
    }

    static OutMsg nameInvalid() {
        return MessageFactory.text("Please type a valid full name (letters only, 2-100 characters).");
    }

    static OutMsg doctorList(List<Doctor> doctors) {
        List<Row> rows = doctors.stream()
                .map(d -> new Row("doc_" + d.id(), d.name(),
                        d.specialization() == null ? "General" : d.specialization()))
                .toList();
        String extra = doctors.size() > 10 ? "\n(Only the first 10 doctors are shown)" : "";
        return MessageFactory.list("Which doctor would you like to visit?" + BACK_HINT + extra,
                "Choose a doctor", "Doctors", rows);
    }

    /**
     * Doctor choice while rescheduling (issue #17): the original doctor first
     * (marked as the current doctor) plus same-specialization alternatives.
     * Row ids stay doc_<id> so the normal doctor step handles the tap.
     */
    static OutMsg rescheduleDoctorList(List<Doctor> doctors, UUID originalDoctorId) {
        List<Row> rows = doctors.stream()
                .map(d -> new Row("doc_" + d.id(), d.name(),
                        (d.id().equals(originalDoctorId) ? "Your current doctor • " : "")
                                + (d.specialization() == null ? "General" : d.specialization())))
                .toList();
        String extra = doctors.size() > 10 ? "\n(Only the first 10 doctors are shown)" : "";
        return MessageFactory.list(
                "Rescheduling your appointment. Your current appointment stays in place "
                        + "until you confirm a new slot.\nWhich doctor would you like to visit?"
                        + BACK_HINT + extra,
                "Choose a doctor", "Doctors", rows);
    }

    /**
     * List of bookable dates (issue #32: only dates with at least one
     * bookable window, so today/tomorrow may be absent; labels are computed
     * against {@code today}, not list position). Row ids are
     * date_<yyyy-MM-dd>; patients may also type a date. An empty list says
     * so plainly instead of offering days with no slots. While rescheduling
     * with a same-specialization alternative available, a
     * {@code change_doctor} row lets the patient switch doctor without
     * losing the original appointment (issue #17).
     */
    static OutMsg dateChoice(String doctorName, List<LocalDate> dates, LocalDate today,
                             String intro, boolean offerDoctorChange) {
        String body = (intro == null ? "" : intro + "\n\n")
                + (dates.isEmpty()
                        ? doctorName + " has no available slots in the next 7 days. "
                                + "Please try again later or talk to reception." + BACK_HINT
                        : doctorName + " appointment.\nWhich day? Choose below or type a date (e.g. "
                                + DATE_EXAMPLE + ")." + BACK_HINT);
        List<Row> rows = new ArrayList<>();
        for (LocalDate d : dates) {
            String title = d.equals(today) ? "Today (" + d.format(Fmt.SHORT_DATE) + ")"
                    : d.equals(today.plusDays(1)) ? "Tomorrow (" + d.format(Fmt.SHORT_DATE) + ")"
                    : d.format(Fmt.DAY_DATE);
            rows.add(new Row("date_" + d, title, null));
        }
        if (offerDoctorChange) {
            rows.add(new Row("change_doctor", "Change doctor", "Same-specialization doctors"));
        }
        rows.add(new Row("menu", "Main menu", null));
        return MessageFactory.list(body, "Choose date", "Available days", rows);
    }

    static OutMsg dateNotUnderstood() {
        return MessageFactory.text("Sorry, I couldn't read that date. Type it like " + DATE_EXAMPLE
                + " or 25 Dec, or choose from the list below 👇");
    }

    static OutMsg dateOutOfRange(LocalDate first, LocalDate last) {
        return MessageFactory.text("Appointments can be booked from " + first.format(Fmt.SHORT_DATE)
                + " to " + last.format(Fmt.SHORT_DATE) + ". Please choose a date below 👇");
    }

    static String noSlotsLine(LocalDate date) {
        return date.format(Fmt.DATE) + " has no available slots. Choose another day:";
    }

    static OutMsg windowList(String doctorName, LocalDate date, List<SlotWindow> windows) {
        List<Row> rows = windows.stream()
                .map(w -> new Row("win_" + w.id(),
                        Fmt.window(w.start(), w.end()),
                        w.seatsLeft() + " seat(s) available"))
                .toList();
        return MessageFactory.list(
                doctorName + " - " + date.format(Fmt.DATE) + "\nChoose your time window:" + BACK_HINT,
                "Choose time", "Available windows", rows);
    }

    static OutMsg confirm(String doctorName, LocalDate date, LocalTime start, LocalTime end,
                          boolean reschedule) {
        String body = (reschedule ? "Please confirm your new appointment:\n" : "Please confirm:\n")
                + "Doctor: " + doctorName + "\n"
                + "Date: " + date.format(Fmt.DATE) + "\n"
                + "Time window: " + Fmt.window(start, end) + "\n\n"
                + (reschedule
                        ? "Your current appointment will be cancelled only when this new slot is booked.\n"
                        : "")
                + "Note: This is not a fixed time. You will be called during this window according to the queue.";
        return MessageFactory.buttons(body, List.of(
                new Btn("confirm_yes", "Confirm"),
                new Btn("confirm_change", "Change slot"),
                new Btn("menu", "Main menu")));
    }

    static OutMsg booked(BookingService.Booked b) {
        return MessageFactory.buttons("✅ Appointment booked!\n" + bookedDetails(b), List.of(
                new Btn("myappts", "My appointments"),
                new Btn("menu", "Main menu")), b.appointmentId());
    }

    /** Clear success result for a reschedule: new slot booked, previous appointment cancelled. */
    static OutMsg rescheduled(BookingService.Booked b) {
        String body = "✅ Appointment rescheduled!\n" + bookedDetails(b)
                + "\n\nYour previous appointment has been cancelled.";
        return MessageFactory.buttons(body, List.of(
                new Btn("myappts", "My appointments"),
                new Btn("menu", "Main menu")), b.appointmentId());
    }

    private static String bookedDetails(BookingService.Booked b) {
        return "Doctor: " + b.doctorName() + "\n"
                + "Date: " + b.date().format(Fmt.DATE) + "\n"
                + "Time window: " + Fmt.window(b.start(), b.end()) + "\n"
                + "Queue number: " + b.queuePosition() + "\n"
                + b.expectedNote() + "\n\n"
                + "This is an estimated time; you will be called according to the clinic queue.";
    }

    /** Intro shown at the reschedule date step: nothing is lost until a new slot is confirmed. */
    static String rescheduleLine() {
        return "Rescheduling your appointment. Your current appointment stays in place "
                + "until you confirm a new slot.";
    }

    /** Intro when the original doctor is inactive and a same-specialization doctor is preselected. */
    static String rescheduleWithAlternativeLine(String originalDoctorName, String alternativeDoctorName) {
        return originalDoctorName + " is currently unavailable, so " + alternativeDoctorName
                + " (same specialization) is selected. Your current appointment stays in place "
                + "until you confirm a new slot.";
    }

    /** Replacement window filled first: the original appointment is unchanged, choose again. */
    static OutMsg rescheduleWindowFull() {
        return MessageFactory.text("Sorry, this time window is now full, so nothing was changed — "
                + "your current appointment is still in place. Please choose another below 👇");
    }

    /** A same-day appointment already exists: the original appointment is unchanged, choose again. */
    static OutMsg rescheduleAlreadyBooked() {
        return MessageFactory.text("You already have an appointment with this doctor on this day, "
                + "so nothing was changed — your current appointment still needs rescheduling. "
                + "Please choose another day or doctor below 👇");
    }

    static OutMsg noAlternativeDoctors() {
        return MessageFactory.text("No other doctor with the same specialization is currently "
                + "available. Your current appointment has not been changed.");
    }

    /** No doctor can take the reschedule right now; the original appointment is unchanged. */
    static OutMsg rescheduleUnavailable() {
        return MessageFactory.text("Sorry, no doctor is currently available to reschedule this "
                + "appointment, so nothing was changed. Please contact the reception.");
    }

    /** Stale/duplicate reschedule tap: no further change was made; say so plainly. */
    static OutMsg rescheduleGone() {
        return MessageFactory.text("This appointment can no longer be rescheduled — it may already "
                + "have been rescheduled or cancelled. No further change was made.");
    }

    static OutMsg alreadyBooked() {
        return MessageFactory.buttons(
                "You already have an appointment with this doctor on this day. View or cancel it under 'My appointments'.",
                List.of(new Btn("myappts", "My appointments"), new Btn("menu", "Main menu")));
    }

    static OutMsg windowFull() {
        return MessageFactory.text("Sorry, this time window is now full. Please choose another below 👇");
    }

    static OutMsg windowPast() {
        return MessageFactory.text("Sorry, this time window has already passed. Please choose another below 👇");
    }

    static OutMsg noAppointments() {
        return MessageFactory.buttons("You have no upcoming appointments.",
                List.of(new Btn("book", "Book appointment"), new Btn("menu", "Main menu")));
    }

    static OutMsg appointmentList(List<AppointmentView> list) {
        List<Row> rows = list.stream()
                .map(a -> new Row("appt_" + a.id(), a.doctorName(),
                        a.date().format(Fmt.SHORT_DATE) + ", " + Fmt.window(a.start(), a.end())))
                .toList();
        return MessageFactory.list("Your upcoming appointments. Choose one for details or cancellation:" + BACK_HINT,
                "Appointments", "Upcoming", rows);
    }

    static OutMsg appointmentActions(AppointmentView a) {
        String body = "Doctor: " + a.doctorName() + "\n"
                + "Date: " + a.date().format(Fmt.DATE) + "\n"
                + "Time window: " + Fmt.window(a.start(), a.end()) + "\n"
                + "Queue number: " + a.queuePosition() + "\n\n"
                + "Do you want to cancel this appointment?";
        return MessageFactory.buttons(body, List.of(
                new Btn("cancelyes_" + a.id(), "Cancel appointment"),
                new Btn("menu", "Keep it")));
    }

    static OutMsg cancelled() {
        return MessageFactory.text("Your appointment has been cancelled.");
    }

    /** Stale/duplicate button tap: nothing was changed; say so plainly instead of staying silent. */
    static OutMsg appointmentGone() {
        return MessageFactory.text("This appointment is no longer active, so it cannot be cancelled "
                + "again — it may already be cancelled or completed. No change was made.");
    }

    static OutMsg noDoctors() {
        return MessageFactory.text("No doctors are currently available. Please contact the reception.");
    }

    static OutMsg pickFromOptions() {
        return MessageFactory.text("Please choose one of the options below 👇");
    }

    static OutMsg handoff() {
        return MessageFactory.text("Your message has been sent to the reception. They will contact you shortly.\n"
                + "Type 'menu' to restart the bot.");
    }

    /** STOP confirmation: the one message that still goes out after opt-out. */
    static OutMsg optedOut(Clinic c) {
        return MessageFactory.textExemptFromOptOut(
                "You have been unsubscribed from " + c.name() + " WhatsApp messages.\n"
                        + "You will no longer receive appointment reminders or updates here.\n"
                        + "Send START anytime to subscribe again, or call the clinic: "
                        + c.displayPhone());
    }

    static OutMsg optedIn(Clinic c) {
        return MessageFactory.text(
                "Welcome back! You are subscribed to " + c.name()
                        + " WhatsApp messages again.");
    }

    static OutMsg emergency(Clinic c) {
        // Safety reply: exempt from the opt-out gate (issue #38).
        return MessageFactory.textExemptFromOptOut("⚠️ If this is a medical emergency, call 112 immediately "
                + "(or 108 for an ambulance) or go to the nearest hospital emergency department.\n"
                + "Clinic: " + c.displayPhone() + "\n"
                + "This bot is not an emergency service.");
    }
}
