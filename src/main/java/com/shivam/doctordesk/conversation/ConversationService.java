package com.shivam.doctordesk.conversation;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository;
import com.shivam.doctordesk.infrastructure.persistence.SessionRepository.ChatSession;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage;
import com.shivam.doctordesk.whatsapp.inbound.InboundMessage.Kind;

/**
 * State machine.handle() performs DB work and returns the messages to send (List<OutMsg>).
 * Actual sending happens after the DB transaction commits (WebhookProcessor), so database locks are not held during Meta API calls.
 *
 * Flow:
 *   IDLE --book--> [AWAITING_DOCTOR] --doc_<id>--> AWAITING_DATE --date_<yyyy-MM-dd> or typed date--> AWAITING_WINDOW
 *        --win_<id>--> AWAITING_CONFIRM --confirm_yes--> BOOKED_EXPECTED
 * Global in every state: menu, reception (HUMAN_HANDOFF), emergency words, myappts, appt_<id>, cancelyes_<id>.
 * cancelyes_<id> is routed before the HUMAN_HANDOFF silence below: the unavailability notice's
 * cancel button (issue #15) must work even while a receptionist has the chat, and a stale tap
 * still gets a clear reply instead of silence. Other input stays silent during handoff.
 * AWAITING_DOCTOR is skipped when there is only one doctor. Dates are limited to today plus the next 6 days.
 * Unrecognised free text or unsupported media moves the session to HUMAN_HANDOFF, except at AWAITING_DATE,
 * where typed text is read as a date and unreadable input re-prompts.
 */
@Service
public class ConversationService {

    private static final Logger LOG = LoggerFactory.getLogger(ConversationService.class);

    private static final Duration FLOW_TIMEOUT = Duration.ofMinutes(30);
    private static final Duration HANDOFF_TIMEOUT = Duration.ofHours(12);

    /** Booking horizon: today plus the next 6 days. */
    private static final int BOOKING_DAYS = 7;

    private static final Set<String> MENU_WORDS =
            Set.of("menu", "hi", "hii", "hello", "hey", "hlo", "start", "namaste");

    private static final List<String> EMERGENCY_WORDS = List.of(
            "chest pain", "heart attack", "emergency", "accident", "bleeding", "unconscious",
            "cannot breathe", "can't breathe", "saans nahi", "seene me dard", "seene mein dard", "behosh");

    /** Result of one step: the new state, context, and messages to send. */
    private record Step(State state, SessionContext ctx, List<OutMsg> out, boolean silent) {

        static Step of(State state, SessionContext ctx, OutMsg... msgs) {
            return new Step(state, ctx, List.of(msgs), false);
        }

        static Step silent(State state, SessionContext ctx) {
            return new Step(state, ctx, List.of(), true);
        }

        Step withPrefix(OutMsg first) {
            List<OutMsg> all = new ArrayList<>();
            all.add(first);
            all.addAll(out);
            return new Step(state, ctx, all, silent);
        }
    }

    private final ClinicRepository clinics;
    private final BookingRepository booking;
    private final SessionRepository sessions;
    private final MessageLogRepository messageLog;
    private final BookingService bookingService;
    private final HandoffNotifier handoff;
    private final JsonSupport json;

    public ConversationService(ClinicRepository clinics, BookingRepository booking, SessionRepository sessions,
                               MessageLogRepository messageLog, BookingService bookingService,
                               HandoffNotifier handoff, JsonSupport json) {
        this.clinics = clinics;
        this.booking = booking;
        this.sessions = sessions;
        this.messageLog = messageLog;
        this.bookingService = bookingService;
        this.handoff = handoff;
        this.json = json;
    }

    @Transactional
    public List<OutMsg> handle(Clinic clinic, InboundMessage in) {
        // 1. Deduplicate: if wamid was already processed, do nothing
        if (!messageLog.insertInbound(clinic.id(), in)) {
            LOG.info("Duplicate inbound ignored wamid={}", in.wamid());
            return List.of();
        }

        UUID patientId = booking.upsertPatient(clinic.id(), in.fromPhone());

        // 2. Lock the session row so a patient’s messages process serially
        ChatSession session = sessions.lockOrCreate(clinic.id(), in.fromPhone());
        State state = State.from(session.state());
        SessionContext ctx = readContext(session.contextJson());

        // 3. Handle timeouts
        OffsetDateTime now = OffsetDateTime.now();
        if (state.inBookingFlow() && session.updatedAt().plus(FLOW_TIMEOUT).isBefore(now)) {
            state = State.IDLE;
            ctx = SessionContext.empty();
        }
        if (state == State.HUMAN_HANDOFF && session.updatedAt().plus(HANDOFF_TIMEOUT).isBefore(now)) {
            state = State.IDLE;
            ctx = SessionContext.empty();
        }

        // 4. Decide and persist
        Step step = decide(clinic, patientId, state, ctx, in);
        if (step.silent()) {
            sessions.touchInbound(session.id());
        } else {
            sessions.save(session.id(), step.state().name(), json.toJson(step.ctx()));
        }
        return step.out();
    }

    // ------------------------------------------------------------------ routing

    private Step decide(Clinic clinic, UUID patientId, State state, SessionContext ctx, InboundMessage in) {
        String text = in.kind() == Kind.TEXT ? norm(in.text()) : "";
        String id = (in.kind() == Kind.REPLY && in.replyId() != null) ? in.replyId() : "";

        if (isEmergency(text)) {
            return Step.of(state, ctx, Replies.emergency(clinic));
        }
        if (id.equals("menu") || MENU_WORDS.contains(text)) {
            return toMenu(clinic);
        }
        // Before the handoff silence: cancelling from the unavailability
        // notice (or My appointments) is an explicit patient action on a
        // specific appointment, so it is handled — and answered, including
        // the stale case — even during HUMAN_HANDOFF (issue #15).
        if (id.startsWith("cancelyes_")) {
            return cancelAppointment(clinic, patientId, id);
        }
        if (state == State.HUMAN_HANDOFF) {
            return Step.silent(state, ctx); // The receptionist is handling the chat; keep the bot silent
        }
        if (id.equals("reception") || wantsReception(text)) {
            return toHuman(clinic, in);
        }
        if (id.startsWith("appt_")) {
            return showAppointmentActions(clinic, patientId, id);
        }
        if (id.equals("myappts") || wantsMyAppointments(text)) {
            return showMyAppointments(clinic, patientId);
        }
        if (id.equals("book") || (!state.inBookingFlow() && wantsBooking(text))) {
            return startBooking(clinic);
        }
        // At the date step any typed text is read as a date; unreadable input re-prompts instead of handing off.
        if (state == State.AWAITING_DATE && in.kind() == Kind.TEXT) {
            return onTypedDate(clinic, ctx, text);
        }
        // Input outside the template flow (unrecognised free text or unsupported media) goes to a human.
        // Template button taps continue below, so stale or invalid buttons still re-prompt.
        if (in.kind() != Kind.REPLY) {
            return toHuman(clinic, in);
        }

        return switch (state) {
            case AWAITING_DOCTOR -> onDoctor(clinic, ctx, id);
            case AWAITING_DATE -> onDate(clinic, ctx, id);
            case AWAITING_WINDOW -> onWindow(clinic, ctx, id);
            case AWAITING_CONFIRM -> onConfirm(clinic, patientId, ctx, id);
            default -> toMenu(clinic);
        };
    }

    // ------------------------------------------------------------------ state handlers

    private Step onDoctor(Clinic clinic, SessionContext ctx, String id) {
        Optional<UUID> docId = uuidAfter(id, "doc_");
        if (docId.isPresent()) {
            Optional<Doctor> doctor = clinics.findDoctor(clinic.id(), docId.get());
            if (doctor.isPresent()) {
                return toDate(clinic, ctx.withDoctor(doctor.get().id()).withDate(null).withWindow(null), doctor.get());
            }
        }
        return reprompt(clinic, State.AWAITING_DOCTOR, ctx, Replies.pickFromOptions());
    }

    private Step onDate(Clinic clinic, SessionContext ctx, String id) {
        LocalDate today = LocalDate.now(clinic.zone());
        Optional<LocalDate> date = switch (id) {
            // date_today / date_tomorrow come from date messages sent before the date list existed
            case "date_today" -> Optional.of(today);
            case "date_tomorrow" -> Optional.of(today.plusDays(1));
            default -> id.startsWith("date_") ? parseDate(id.substring("date_".length())) : Optional.empty();
        };
        if (date.isEmpty()) {
            return reprompt(clinic, State.AWAITING_DATE, ctx, Replies.pickFromOptions());
        }
        return toWindowsIfBookable(clinic, ctx, date.get());
    }

    private Step onTypedDate(Clinic clinic, SessionContext ctx, String text) {
        Optional<LocalDate> date = DateInput.parse(text, LocalDate.now(clinic.zone()));
        if (date.isEmpty()) {
            return reprompt(clinic, State.AWAITING_DATE, ctx, Replies.dateNotUnderstood());
        }
        return toWindowsIfBookable(clinic, ctx, date.get());
    }

    private Step toWindowsIfBookable(Clinic clinic, SessionContext ctx, LocalDate date) {
        LocalDate today = LocalDate.now(clinic.zone());
        LocalDate last = today.plusDays(BOOKING_DAYS - 1L);
        if (date.isBefore(today) || date.isAfter(last)) {
            return reprompt(clinic, State.AWAITING_DATE, ctx, Replies.dateOutOfRange(today, last));
        }
        return toWindows(clinic, ctx.withDate(date.toString()).withWindow(null));
    }

    private Step onWindow(Clinic clinic, SessionContext ctx, String id) {
        Optional<UUID> winId = uuidAfter(id, "win_");
        if (winId.isPresent()) {
            Optional<SlotWindow> window = booking.findWindow(clinic.id(), winId.get());
            boolean matchesContext = window.isPresent()
                    && ctx.doctorId() != null && ctx.date() != null
                    && window.get().doctorId().toString().equals(ctx.doctorId())
                    && window.get().date().toString().equals(ctx.date());
            if (matchesContext && window.get().seatsLeft() > 0) {
                return toConfirm(clinic, ctx.withWindow(window.get().id().toString()), window.get());
            }
            if (matchesContext) { // The window became full during processing
                return toWindows(clinic, ctx.withWindow(null)).withPrefix(Replies.windowFull());
            }
        }
        return reprompt(clinic, State.AWAITING_WINDOW, ctx, Replies.pickFromOptions());
    }

    private Step onConfirm(Clinic clinic, UUID patientId, SessionContext ctx, String id) {
        if (id.equals("confirm_change")) {
            return toWindows(clinic, ctx.withWindow(null));
        }
        if (id.equals("confirm_yes")) {
            Optional<UUID> doctorId = parseUuid(ctx.doctorId());
            Optional<UUID> windowId = parseUuid(ctx.windowId());
            if (doctorId.isEmpty() || windowId.isEmpty()) {
                return startBooking(clinic);
            }
            String doctorName = clinics.findDoctor(clinic.id(), doctorId.get()).map(Doctor::name).orElse("Doctor");
            BookingService.Result result =
                    bookingService.book(clinic.id(), patientId, doctorId.get(), windowId.get(), doctorName);

            return switch (result) {
                case BookingService.Booked b ->
                        Step.of(State.BOOKED_EXPECTED, SessionContext.empty(), Replies.booked(b));
                case BookingService.Full f ->
                        toWindows(clinic, ctx.withWindow(null)).withPrefix(Replies.windowFull());
                case BookingService.AlreadyBooked a ->
                        Step.of(State.BOOKED_EXPECTED, SessionContext.empty(), Replies.alreadyBooked());
            };
        }
        return reprompt(clinic, State.AWAITING_CONFIRM, ctx, Replies.pickFromOptions());
    }

    // ------------------------------------------------------------------ step builders

    private Step toMenu(Clinic clinic) {
        return Step.of(State.IDLE, SessionContext.empty(), Replies.menu(clinic));
    }

    /** Single hand-off point for input the state machine cannot handle; the planned LLM fallback plugs in here. */
    private Step toHuman(Clinic clinic, InboundMessage in) {
        handoff.requested(clinic, in.fromPhone());
        return Step.of(State.HUMAN_HANDOFF, SessionContext.empty(), Replies.handoff());
    }

    private Step startBooking(Clinic clinic) {
        List<Doctor> doctors = clinics.findActiveDoctors(clinic.id());
        if (doctors.isEmpty()) {
            return Step.of(State.IDLE, SessionContext.empty(), Replies.noDoctors(), Replies.menu(clinic));
        }
        if (doctors.size() == 1) { // Skip the doctor prompt when only one doctor is available
            Doctor only = doctors.get(0);
            return toDate(clinic, SessionContext.empty().withDoctor(only.id()), only);
        }
        return Step.of(State.AWAITING_DOCTOR, SessionContext.empty(), Replies.doctorList(doctors));
    }

    private Step toDate(Clinic clinic, SessionContext ctx, Doctor doctor) {
        return Step.of(State.AWAITING_DATE, ctx, Replies.dateChoice(doctor.name(), bookableDates(clinic), null));
    }

    private Step toDateFromContext(Clinic clinic, SessionContext ctx) {
        Optional<Doctor> doctor = parseUuid(ctx.doctorId()).flatMap(d -> clinics.findDoctor(clinic.id(), d));
        return doctor.isPresent() ? toDate(clinic, ctx, doctor.get()) : startBooking(clinic);
    }

    private Step toWindows(Clinic clinic, SessionContext ctx) {
        Optional<Doctor> doctor = parseUuid(ctx.doctorId()).flatMap(d -> clinics.findDoctor(clinic.id(), d));
        if (doctor.isEmpty() || ctx.date() == null) {
            return startBooking(clinic);
        }
        LocalDate date = LocalDate.parse(ctx.date());
        List<SlotWindow> open = openWindows(clinic, doctor.get().id(), date);
        if (open.isEmpty()) {
            return Step.of(State.AWAITING_DATE, ctx.withDate(null).withWindow(null),
                    Replies.dateChoice(doctor.get().name(), bookableDates(clinic), Replies.noSlotsLine(date)));
        }
        return Step.of(State.AWAITING_WINDOW, ctx.withWindow(null),
                Replies.windowList(doctor.get().name(), date, open));
    }

    private Step toConfirm(Clinic clinic, SessionContext ctx, SlotWindow window) {
        String doctorName = clinics.findDoctor(clinic.id(), window.doctorId()).map(Doctor::name).orElse("Doctor");
        return Step.of(State.AWAITING_CONFIRM, ctx,
                Replies.confirm(doctorName, window.date(), window.start(), window.end()));
    }

    /** Rebuild the current state prompt after invalid input. */
    private Step promptFor(Clinic clinic, State state, SessionContext ctx) {
        return switch (state) {
            case AWAITING_DOCTOR -> startBooking(clinic);
            case AWAITING_DATE -> toDateFromContext(clinic, ctx);
            case AWAITING_WINDOW -> toWindows(clinic, ctx);
            case AWAITING_CONFIRM -> parseUuid(ctx.windowId())
                    .flatMap(w -> booking.findWindow(clinic.id(), w))
                    .map(w -> toConfirm(clinic, ctx, w))
                    .orElseGet(() -> toWindows(clinic, ctx.withWindow(null)));
            default -> toMenu(clinic);
        };
    }

    private Step reprompt(Clinic clinic, State state, SessionContext ctx, OutMsg prefix) {
        return promptFor(clinic, state, ctx).withPrefix(prefix);
    }

    // ------------------------------------------------------------------ my appointments / cancel

    private Step showMyAppointments(Clinic clinic, UUID patientId) {
        List<AppointmentView> list =
                booking.upcomingForPatient(clinic.id(), patientId, LocalDate.now(clinic.zone()));
        if (list.isEmpty()) {
            return Step.of(State.IDLE, SessionContext.empty(), Replies.noAppointments());
        }
        return Step.of(State.IDLE, SessionContext.empty(), Replies.appointmentList(list));
    }

    private Step showAppointmentActions(Clinic clinic, UUID patientId, String id) {
        Optional<AppointmentView> appt = uuidAfter(id, "appt_")
                .flatMap(a -> booking.findActiveAppointment(clinic.id(), patientId, a));
        if (appt.isEmpty()) {
            return Step.of(State.IDLE, SessionContext.empty(), Replies.appointmentGone(), Replies.menu(clinic));
        }
        return Step.of(State.IDLE, SessionContext.empty(), Replies.appointmentActions(appt.get()));
    }

    private Step cancelAppointment(Clinic clinic, UUID patientId, String id) {
        Optional<UUID> apptId = uuidAfter(id, "cancelyes_");
        boolean cancelled = apptId.isPresent() && booking.cancel(clinic.id(), patientId, apptId.get());
        return Step.of(State.IDLE, SessionContext.empty(),
                cancelled ? Replies.cancelled() : Replies.appointmentGone(), Replies.menu(clinic));
    }

    // ------------------------------------------------------------------ helpers

    /** Today plus the next BOOKING_DAYS - 1 days, in the clinic's time zone. */
    private static List<LocalDate> bookableDates(Clinic clinic) {
        LocalDate today = LocalDate.now(clinic.zone());
        return IntStream.range(0, BOOKING_DAYS).mapToObj(today::plusDays).toList();
    }

    private static Optional<LocalDate> parseDate(String iso) {
        try {
            return Optional.of(LocalDate.parse(iso));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private List<SlotWindow> openWindows(Clinic clinic, UUID doctorId, LocalDate date) {
        List<SlotWindow> all = booking.findOpenWindows(clinic.id(), doctorId, date);
        if (!date.equals(LocalDate.now(clinic.zone()))) {
            return all;
        }
        LocalTime nowLocal = LocalTime.now(clinic.zone());
        return all.stream().filter(w -> w.end().isAfter(nowLocal)).toList(); // Do not show windows that have already started
    }

    private SessionContext readContext(String contextJson) {
        if (contextJson == null || contextJson.isBlank()) {
            return SessionContext.empty();
        }
        try {
            SessionContext c = json.fromJson(contextJson, SessionContext.class);
            return c == null ? SessionContext.empty() : c;
        } catch (Exception e) {
            LOG.warn("Bad session context; resetting");
            return SessionContext.empty();
        }
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isEmergency(String text) {
        return !text.isEmpty() && EMERGENCY_WORDS.stream().anyMatch(text::contains);
    }

    private static boolean wantsReception(String text) {
        return text.contains("reception") || text.contains("human") || text.contains("talk to");
    }

    private static boolean wantsMyAppointments(String text) {
        return text.contains("my appointment") || text.contains("meri appointment") || text.contains("cancel");
    }

    private static boolean wantsBooking(String text) {
        return text.contains("book") || text.contains("appointment") || text.contains("doctor");
    }

    private static Optional<UUID> uuidAfter(String id, String prefix) {
        return id.startsWith(prefix) ? parseUuid(id.substring(prefix.length())) : Optional.empty();
    }

    private static Optional<UUID> parseUuid(String s) {
        if (s == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(s));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
