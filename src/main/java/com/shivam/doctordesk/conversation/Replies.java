package com.shivam.doctordesk.conversation;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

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

    static OutMsg menu(Clinic c) {
        return MessageFactory.buttons(
                "Hello! 🙏 " + c.name() + " welcomes you.\nHow can I help?",
                List.of(new Btn("book", "Book appointment"),
                        new Btn("myappts", "My appointments"),
                        new Btn("reception", "Talk to reception")));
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

    /** List of bookable dates (first = today). Row ids are date_<yyyy-MM-dd>; patients may also type a date. */
    static OutMsg dateChoice(String doctorName, List<LocalDate> dates, String intro) {
        String body = (intro == null ? "" : intro + "\n\n")
                + doctorName + " appointment.\nWhich day? Choose below or type a date (e.g. "
                + DATE_EXAMPLE + ")." + BACK_HINT;
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < dates.size(); i++) {
            LocalDate d = dates.get(i);
            String title = switch (i) {
                case 0 -> "Today (" + d.format(Fmt.SHORT_DATE) + ")";
                case 1 -> "Tomorrow (" + d.format(Fmt.SHORT_DATE) + ")";
                default -> d.format(Fmt.DAY_DATE);
            };
            rows.add(new Row("date_" + d, title, null));
        }
        rows.add(new Row("menu", "Main menu", null));
        return MessageFactory.list(body, "Choose date", "Next " + dates.size() + " days", rows);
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

    static OutMsg confirm(String doctorName, LocalDate date, LocalTime start, LocalTime end) {
        String body = "Please confirm:\n"
                + "Doctor: " + doctorName + "\n"
                + "Date: " + date.format(Fmt.DATE) + "\n"
                + "Time window: " + Fmt.window(start, end) + "\n\n"
                + "Note: This is not a fixed time. You will be called during this window according to the queue.";
        return MessageFactory.buttons(body, List.of(
                new Btn("confirm_yes", "Confirm"),
                new Btn("confirm_change", "Change slot"),
                new Btn("menu", "Main menu")));
    }

    static OutMsg booked(BookingService.Booked b) {
        String body = "✅ Appointment booked!\n"
                + "Doctor: " + b.doctorName() + "\n"
                + "Date: " + b.date().format(Fmt.DATE) + "\n"
                + "Time window: " + Fmt.window(b.start(), b.end()) + "\n"
                + "Queue number: " + b.queuePosition() + "\n"
                + b.expectedNote() + "\n\n"
                + "This is an estimated time; you will be called according to the clinic queue.";
        return MessageFactory.buttons(body, List.of(
                new Btn("myappts", "My appointments"),
                new Btn("menu", "Main menu")), b.appointmentId());
    }

    static OutMsg alreadyBooked() {
        return MessageFactory.buttons(
                "You already have an appointment with this doctor on this day. View or cancel it under 'My appointments'.",
                List.of(new Btn("myappts", "My appointments"), new Btn("menu", "Main menu")));
    }

    static OutMsg windowFull() {
        return MessageFactory.text("Sorry, this time window is now full. Please choose another below 👇");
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

    static OutMsg emergency(Clinic c) {
        return MessageFactory.text("⚠️ If this is a medical emergency, call 112 immediately "
                + "(or 108 for an ambulance) or go to the nearest hospital emergency department.\n"
                + "Clinic: " + c.displayPhone() + "\n"
                + "This bot is not an emergency service.");
    }
}
