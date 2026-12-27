package com.shivam.doctordesk.conversation;

import java.time.Duration;
import java.time.Instant;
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.booking.BookingService;
import com.shivam.doctordesk.common.Fmt;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.conversation.HandoffNotifier.HandoffRequest;
import com.shivam.doctordesk.infrastructure.persistence.HandoffRepository.Reason;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.AppointmentView;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.ReschedulableAppointment;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Patient;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.infrastructure.persistence.MessageLogRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.AuditEventType;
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
 * Global in every state: menu, reception (HUMAN_HANDOFF), emergency words, myappts, appt_<id>,
 * cancelyes_<id>, resched_<id>.
 * cancelyes_<id> and resched_<id> are routed before the HUMAN_HANDOFF silence below: the
 * unavailability notice's buttons (issues #15/#17) must work even while a receptionist has the
 * chat, and a stale tap still gets a clear reply instead of silence. Other input stays silent
 * during handoff.
 * resched_<id> enters this same booking flow with the affected appointment's doctor preselected
 * (same-specialization alternatives via the change_doctor row where supported) and the original
 * appointment id in the session context; confirm then books the replacement and cancels the
 * original atomically (BookingService.reschedule), so abandoning or failing the flow never
 * loses the existing booking.
 * AWAITING_DOCTOR is skipped when there is only one doctor. Dates are limited to today plus the next 6 days,
 * and the date list only offers dates with at least one bookable window (issue #32); today's windows
 * that have already ended are never offered, and a stale tap on one is bounced back to the window list.
 * Unrecognised free text or unsupported media moves the session to HUMAN_HANDOFF, except at AWAITING_DATE,
 * where typed text is read as a date and unreadable input re-prompts.
 * Entering HUMAN_HANDOFF (and emergency keywords, which keep the current state) opens exactly one
 * handoff episode and alerts the clinic's staff number(s) via {@link HandoffNotifier} (issue #25);
 * repeat messages during handoff stay silent and never re-notify, and leaving handoff
 * (menu / cancel / reschedule / 12-hour timeout) closes the episode.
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

    /** Exact opt-out keywords (issue #38): honoured in every state, incl. handoff. */
    private static final Set<String> OPT_OUT_WORDS =
            Set.of("stop", "unsubscribe", "opt out", "optout", "opt-out");

    /** Exact opt-in keywords; "start" doubles as a menu word when not opted out. */
    private static final Set<String> OPT_IN_WORDS =
            Set.of("start", "subscribe", "opt in", "optin", "opt-in");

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
    private final PortalDirectoryRepository directory;
    private final JsonSupport json;

    public ConversationService(ClinicRepository clinics, BookingRepository booking, SessionRepository sessions,
                               MessageLogRepository messageLog, BookingService bookingService,
                               HandoffNotifier handoff, PortalDirectoryRepository directory,
                               JsonSupport json) {
        this.clinics = clinics;
        this.booking = booking;
        this.sessions = sessions;
        this.messageLog = messageLog;
        this.bookingService = bookingService;
        this.handoff = handoff;
        this.directory = directory;
        this.json = json;
    }

    @Transactional
    public List<OutMsg> handle(Clinic clinic, InboundMessage in) {
        // 1. Deduplicate: if wamid was already processed, do nothing
        if (!messageLog.insertInbound(clinic.id(), in)) {
            LOG.info("Duplicate inbound ignored wamid={}", in.wamid());
            return List.of();
        }

        Patient patient = booking.resolvePatient(clinic.id(), in.fromPhone(), in.profileName());

        // 2. Lock the session row so a patient’s messages process serially
        ChatSession session = sessions.lockOrCreate(clinic.id(), in.fromPhone());
        State state = State.from(session.state());
        SessionContext ctx = readContext(session.contextJson());

        // 3. Handle timeouts
        State enteredState = state;
        OffsetDateTime now = OffsetDateTime.now();
        if (state.inBookingFlow() && session.updatedAt().plus(FLOW_TIMEOUT).isBefore(now)) {
            state = State.IDLE;
            ctx = SessionContext.empty();
        }
        boolean handoffTimedOut = state == State.HUMAN_HANDOFF
                && session.updatedAt().plus(HANDOFF_TIMEOUT).isBefore(now);
        if (handoffTimedOut) {
            state = State.IDLE;
            ctx = SessionContext.empty();
            // Close the stale episode first, so this same message can open
            // (and notify) a fresh one if it hands off again (issue #25).
            handoff.episodeEnded(clinic, in.fromPhone(), "HANDOFF_TIMEOUT");
        }

        // 4. Decide and persist
        Step step = decide(clinic, patient, state, ctx, in);
        if (enteredState == State.HUMAN_HANDOFF && !handoffTimedOut
                && step.state() != State.HUMAN_HANDOFF) {
            // Menu / cancel / reschedule tap left handoff: stop escalation.
            handoff.episodeEnded(clinic, in.fromPhone(), "PATIENT_LEFT_HANDOFF");
        }
        if (step.silent() && step.state() == State.HUMAN_HANDOFF) {
            // Repeat message during handoff: record activity, never re-notify.
            handoff.patientMessagedDuringHandoff(clinic, in.fromPhone());
        }
        if (step.silent()) {
            sessions.touchInbound(session.id());
        } else {
            sessions.save(session.id(), step.state().name(), json.toJson(step.ctx()));
        }
        return step.out();
    }

    /** Persists a STOP/START opt-out change plus its DPDP audit rows. */
    private void recordOptOut(Clinic clinic, String phone, boolean optedOut) {
        List<UUID> patientIds = directory.setOptedOutByPhone(
                clinic.id(), phone, optedOut, "STOP", Instant.now());
        if (patientIds == null) {
            return;
        }
        for (UUID patientId : patientIds) {
            directory.recordAudit(clinic.id(), null, null, "PATIENT",
                    AuditEventType.PATIENT_OPT_OUT_CHANGED, patientId,
                    "optedOut=" + optedOut + " source=STOP");
        }
    }

    // ------------------------------------------------------------------ routing

    private Step decide(Clinic clinic, Patient patient, State state, SessionContext ctx, InboundMessage in) {
        UUID patientId = patient.id();
        String text = in.kind() == Kind.TEXT ? norm(in.text()) : "";
        String id = (in.kind() == Kind.REPLY && in.replyId() != null) ? in.replyId() : "";

        if (OPT_OUT_WORDS.contains(text)) {
            // STOP (issue #38): record the opt-out for every stored phone
            // variant, audit it, and confirm once. From here the
            // OutboundMessenger gate blocks reminders, notifications,
            // staff replies and bot replies until the patient sends START.
            // Works during HUMAN_HANDOFF too: leaving handoff is handled
            // by handle() when the step state changes.
            recordOptOut(clinic, in.fromPhone(), true);
            return Step.of(State.IDLE, SessionContext.empty(), Replies.optedOut(clinic));
        }
        if (OPT_IN_WORDS.contains(text)) {
            if (directory.isOptedOut(clinic.id(), in.fromPhone())) {
                recordOptOut(clinic, in.fromPhone(), false);
                Step menu = toMenu(clinic, patient);
                return menu.withPrefix(Replies.optedIn(clinic));
            }
            return toMenu(clinic, patient);
        }
        if (isEmergency(text)) {
            // Emergency keywords alert staff immediately (issue #25) but keep
            // the conversation state: the patient is told to call emergency
            // services first, and an open episode escalates until staff
            // acknowledge it. Repeat emergency messages reuse the episode.
            notifyHandoff(clinic, patient, in, Reason.EMERGENCY);
            return Step.of(state, ctx, Replies.emergency(clinic));
        }
        if (id.equals("menu") || MENU_WORDS.contains(text)) {
            return toMenu(clinic, patient);
        }
        // Before the handoff silence: cancelling or rescheduling from the
        // unavailability notice (or My appointments) is an explicit patient
        // action on a specific appointment, so it is handled — and answered,
        // including the stale case — even during HUMAN_HANDOFF (issues #15/#17).
        if (id.startsWith("cancelyes_")) {
            return cancelAppointment(clinic, patientId, id);
        }
        if (id.startsWith("resched_")) {
            return startReschedule(clinic, patientId, id);
        }
        if (state == State.HUMAN_HANDOFF) {
            return Step.silent(state, ctx); // The receptionist is handling the chat; keep the bot silent
        }
        if (id.equals("reception") || wantsReception(text)) {
            return toHuman(clinic, patient, in, Reason.RECEPTION_COMMAND);
        }
        if (id.startsWith("appt_")) {
            return showAppointmentActions(clinic, patientId, id);
        }
        if (id.equals("myappts") || wantsMyAppointments(text)) {
            return showMyAppointments(clinic, patientId);
        }
        if (id.equals("book") || (!state.inBookingFlow() && wantsBooking(text))) {
            return startBooking(clinic, patientId);
        }
        // At the date step any typed text is read as a date; unreadable input re-prompts instead of handing off.
        if (state == State.AWAITING_DATE && in.kind() == Kind.TEXT) {
            return onTypedDate(clinic, patientId, ctx, text);
        }
        if (state == State.AWAITING_NAME_INPUT && in.kind() == Kind.TEXT) {
            return onNameInput(clinic, patient, ctx, in.text());
        }
        // Input outside the template flow (unrecognised free text or unsupported media) goes to a human.
        // Template button taps continue below, so stale or invalid buttons still re-prompt.
        if (in.kind() != Kind.REPLY) {
            return toHuman(clinic, patient, in,
                    in.kind() == Kind.UNSUPPORTED ? Reason.UNSUPPORTED_MEDIA : Reason.UNRECOGNISED_TEXT);
        }

        return switch (state) {
            case AWAITING_DOCTOR -> onDoctor(clinic, patientId, ctx, id);
            case AWAITING_DATE -> onDate(clinic, patientId, ctx, id);
            case AWAITING_WINDOW -> onWindow(clinic, patient, ctx, id);
            case AWAITING_NAME_CONFIRM -> onNameConfirm(clinic, patient, ctx, id);
            case AWAITING_NAME_INPUT -> Step.of(state, ctx, Replies.nameAsk());
            case AWAITING_CONFIRM -> onConfirm(clinic, patientId, ctx, id);
            default -> toMenu(clinic, patient);
        };
    }

    // ------------------------------------------------------------------ state handlers

    private Step onDoctor(Clinic clinic, UUID patientId, SessionContext ctx, String id) {
        Optional<UUID> docId = uuidAfter(id, "doc_");
        if (docId.isPresent()) {
            if (ctx.rescheduleAppointmentId() != null) {
                // Rescheduling: only the original doctor or a same-specialization
                // alternative may be chosen, and the original must still be
                // awaiting reschedule — a stale doc_ tap changes nothing.
                Optional<ReschedulableAppointment> appt = rescheduleAppointment(clinic, patientId, ctx);
                if (appt.isEmpty()) {
                    return staleReschedule(clinic);
                }
                Optional<Doctor> chosen = rescheduleChoices(clinic, appt.get()).stream()
                        .filter(d -> d.id().equals(docId.get()))
                        .findFirst();
                if (chosen.isPresent()) {
                    return toDate(clinic, patientId,
                            ctx.withDoctor(chosen.get().id()).withDate(null).withWindow(null),
                            chosen.get(), null);
                }
            } else {
                Optional<Doctor> doctor = clinics.findDoctor(clinic.id(), docId.get());
                if (doctor.isPresent()) {
                    return toDate(clinic, patientId,
                            ctx.withDoctor(doctor.get().id()).withDate(null).withWindow(null),
                            doctor.get(), null);
                }
            }
        }
        return reprompt(clinic, patientId, State.AWAITING_DOCTOR, ctx, Replies.pickFromOptions());
    }

    private Step onDate(Clinic clinic, UUID patientId, SessionContext ctx, String id) {
        if (id.equals("change_doctor") && ctx.rescheduleAppointmentId() != null) {
            return showRescheduleDoctors(clinic, patientId, ctx);
        }
        LocalDate today = LocalDate.now(clinic.zone());
        Optional<LocalDate> date = switch (id) {
            // date_today / date_tomorrow come from date messages sent before the date list existed
            case "date_today" -> Optional.of(today);
            case "date_tomorrow" -> Optional.of(today.plusDays(1));
            default -> id.startsWith("date_") ? parseDate(id.substring("date_".length())) : Optional.empty();
        };
        if (date.isEmpty()) {
            return reprompt(clinic, patientId, State.AWAITING_DATE, ctx, Replies.pickFromOptions());
        }
        return toWindowsIfBookable(clinic, patientId, ctx, date.get());
    }

    private Step onTypedDate(Clinic clinic, UUID patientId, SessionContext ctx, String text) {
        Optional<LocalDate> date = DateInput.parse(text, LocalDate.now(clinic.zone()));
        if (date.isEmpty()) {
            return reprompt(clinic, patientId, State.AWAITING_DATE, ctx, Replies.dateNotUnderstood());
        }
        return toWindowsIfBookable(clinic, patientId, ctx, date.get());
    }

    private Step toWindowsIfBookable(Clinic clinic, UUID patientId, SessionContext ctx, LocalDate date) {
        LocalDate today = LocalDate.now(clinic.zone());
        LocalDate last = today.plusDays(BOOKING_DAYS - 1L);
        if (date.isBefore(today) || date.isAfter(last)) {
            return reprompt(clinic, patientId, State.AWAITING_DATE, ctx, Replies.dateOutOfRange(today, last));
        }
        return toWindows(clinic, patientId, ctx.withDate(date.toString()).withWindow(null));
    }

    private Step onWindow(Clinic clinic, Patient patient, SessionContext ctx, String id) {
        UUID patientId = patient.id();
        Optional<UUID> winId = uuidAfter(id, "win_");
        if (winId.isPresent()) {
            Optional<SlotWindow> window = booking.findWindow(clinic.id(), winId.get());
            boolean matchesContext = window.isPresent()
                    && ctx.doctorId() != null && ctx.date() != null
                    && window.get().doctorId().toString().equals(ctx.doctorId())
                    && window.get().date().toString().equals(ctx.date());
            if (matchesContext && isPast(clinic, window.get())) {
                return toWindows(clinic, patientId, ctx.withWindow(null))
                        .withPrefix(Replies.windowPast());
            }
            if (matchesContext && window.get().seatsLeft() > 0) {
                return toNameOrConfirm(clinic, patient, ctx.withWindow(window.get().id().toString()), window.get());
            }
            if (matchesContext) { // The window became full during processing
                return toWindows(clinic, patientId, ctx.withWindow(null)).withPrefix(
                        ctx.rescheduleAppointmentId() != null
                                ? Replies.rescheduleWindowFull() : Replies.windowFull());
            }
        }
        return reprompt(clinic, patientId, State.AWAITING_WINDOW, ctx, Replies.pickFromOptions());
    }

    private Step toNameOrConfirm(Clinic clinic, Patient patient, SessionContext ctx, SlotWindow window) {
        if (patient.nameConfirmed()) return toConfirm(clinic, ctx, window);
        if (patient.fullName() != null && !patient.fullName().isBlank()) {
            return Step.of(State.AWAITING_NAME_CONFIRM, ctx, Replies.nameConfirm(patient.fullName()));
        }
        return Step.of(State.AWAITING_NAME_INPUT, ctx, Replies.nameAsk());
    }

    private Step onNameConfirm(Clinic clinic, Patient patient, SessionContext ctx, String id) {
        if (id.equals("name_change")) return Step.of(State.AWAITING_NAME_INPUT, ctx, Replies.nameAsk());
        if (id.equals("name_yes") && patient.fullName() != null) {
            booking.confirmPatientName(clinic.id(), patient.id(), patient.fullName());
            return confirmFromContext(clinic, patient.id(), ctx);
        }
        return Step.of(State.AWAITING_NAME_CONFIRM, ctx,
                Replies.pickFromOptions(), Replies.nameConfirm(patient.fullName()));
    }

    private Step onNameInput(Clinic clinic, Patient patient, SessionContext ctx, String raw) {
        String name = raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
        if (!name.matches("[\\p{L}][\\p{L} .'-]{1,99}")) {
            return Step.of(State.AWAITING_NAME_INPUT, ctx, Replies.nameInvalid());
        }
        booking.confirmPatientName(clinic.id(), patient.id(), name);
        return confirmFromContext(clinic, patient.id(), ctx);
    }

    private Step confirmFromContext(Clinic clinic, UUID patientId, SessionContext ctx) {
        return parseUuid(ctx.windowId()).flatMap(w -> booking.findWindow(clinic.id(), w))
                .filter(w -> !isPast(clinic, w))
                .map(w -> toConfirm(clinic, ctx, w))
                .orElseGet(() -> toWindows(clinic, patientId, ctx.withWindow(null)));
    }

    private Step onConfirm(Clinic clinic, UUID patientId, SessionContext ctx, String id) {
        if (id.equals("confirm_change")) {
            return toWindows(clinic, patientId, ctx.withWindow(null));
        }
        if (id.equals("confirm_yes")) {
            Optional<UUID> doctorId = parseUuid(ctx.doctorId());
            Optional<UUID> windowId = parseUuid(ctx.windowId());
            if (doctorId.isEmpty() || windowId.isEmpty()) {
                // A reschedule with a broken context re-enters from the original
                // appointment instead of silently becoming a fresh booking.
                return ctx.rescheduleAppointmentId() != null
                        ? parseUuid(ctx.rescheduleAppointmentId())
                                .map(apptId -> startReschedule(clinic, patientId, apptId))
                                .orElseGet(() -> staleReschedule(clinic))
                        : startBooking(clinic, patientId);
            }
            String doctorName = clinics.findDoctor(clinic.id(), doctorId.get()).map(Doctor::name).orElse("Doctor");

            // The window may have ended while the patient was confirming;
            // never book a past window (a reschedule's original is untouched).
            Optional<SlotWindow> chosen = booking.findWindow(clinic.id(), windowId.get());
            if (chosen.isPresent() && isPast(clinic, chosen.get())) {
                return toWindows(clinic, patientId, ctx.withWindow(null))
                        .withPrefix(Replies.windowPast());
            }

            if (ctx.rescheduleAppointmentId() != null) {
                Optional<UUID> originalId = parseUuid(ctx.rescheduleAppointmentId());
                if (originalId.isEmpty()) {
                    return staleReschedule(clinic);
                }
                BookingService.RescheduleResult result = bookingService.reschedule(
                        clinic.id(), patientId, originalId.get(), doctorId.get(), windowId.get(), doctorName);
                return switch (result) {
                    case BookingService.Rescheduled r ->
                            Step.of(State.BOOKED_EXPECTED, SessionContext.empty(),
                                    Replies.rescheduled(r.booked()));
                    // Replacement unavailable: the original appointment is
                    // unchanged and stays in the context, so choose again.
                    case BookingService.Full f ->
                            toWindows(clinic, patientId, ctx.withWindow(null))
                                    .withPrefix(Replies.rescheduleWindowFull());
                    case BookingService.AlreadyBooked a ->
                            toDateFromContext(clinic, patientId, ctx.withDate(null).withWindow(null))
                                    .withPrefix(Replies.rescheduleAlreadyBooked());
                    case BookingService.Stale s -> staleReschedule(clinic);
                };
            }

            BookingService.Result result =
                    bookingService.book(clinic.id(), patientId, doctorId.get(), windowId.get(), doctorName);

            return switch (result) {
                case BookingService.Booked b ->
                        Step.of(State.BOOKED_EXPECTED, SessionContext.empty(), Replies.booked(b));
                case BookingService.Full f ->
                        toWindows(clinic, patientId, ctx.withWindow(null)).withPrefix(Replies.windowFull());
                case BookingService.AlreadyBooked a ->
                        Step.of(State.BOOKED_EXPECTED, SessionContext.empty(), Replies.alreadyBooked());
            };
        }
        return reprompt(clinic, patientId, State.AWAITING_CONFIRM, ctx, Replies.pickFromOptions());
    }

    // ------------------------------------------------------------------ step builders

    private Step toMenu(Clinic clinic, Patient patient) {
        return Step.of(State.IDLE, SessionContext.empty(), Replies.menu(clinic, patient.fullName()));
    }

    /** Single hand-off point for input the state machine cannot handle; the planned LLM fallback plugs in here. */
    private Step toHuman(Clinic clinic, Patient patient, InboundMessage in, Reason reason) {
        notifyHandoff(clinic, patient, in, reason);
        return Step.of(State.HUMAN_HANDOFF, SessionContext.empty(), Replies.handoff());
    }

    /**
     * Opens the handoff episode and enqueues the staff alert (issue #25) in
     * this transaction; the WhatsApp send itself happens after commit, so a
     * notification failure can never break the patient flow. The snapshot
     * carries clinic/patient/reason/last-message context plus the next
     * active appointment, if any.
     */
    private void notifyHandoff(Clinic clinic, Patient patient, InboundMessage in, Reason reason) {
        Optional<AppointmentView> active = booking
                .upcomingForPatient(clinic.id(), patient.id(), LocalDate.now(clinic.zone()))
                .stream().findFirst();
        String appointmentSummary = active.map(a -> a.doctorName() + ", "
                + a.date().format(Fmt.DATE) + ", " + Fmt.window(a.start(), a.end())
                + " (" + a.status() + ")").orElse(null);
        handoff.requested(new HandoffRequest(
                clinic, patient.id(), in.fromPhone(), patient.fullName(), reason,
                lastMessageSummary(in, reason),
                active.map(AppointmentView::id).orElse(null), appointmentSummary));
    }

    /** Staff-facing summary of the triggering message; never logged. */
    private static String lastMessageSummary(InboundMessage in, Reason reason) {
        return switch (reason) {
            case UNSUPPORTED_MEDIA -> "Unsupported media: "
                    + (in.msgType() == null ? "UNKNOWN" : in.msgType());
            case RECEPTION_COMMAND -> in.kind() == Kind.REPLY
                    ? "Tapped the Reception option"
                    : textOrPlaceholder(in);
            case UNRECOGNISED_TEXT, EMERGENCY -> textOrPlaceholder(in);
        };
    }

    private static String textOrPlaceholder(InboundMessage in) {
        return in.text() == null || in.text().isBlank() ? "(no text message)" : in.text().strip();
    }

    private Step startBooking(Clinic clinic, UUID patientId) {
        List<Doctor> doctors = clinics.findActiveDoctors(clinic.id());
        if (doctors.isEmpty()) {
            return Step.of(State.IDLE, SessionContext.empty(), Replies.noDoctors(), Replies.menu(clinic));
        }
        if (doctors.size() == 1) { // Skip the doctor prompt when only one doctor is available
            Doctor only = doctors.get(0);
            return toDate(clinic, patientId, SessionContext.empty().withDoctor(only.id()), only, null);
        }
        return Step.of(State.AWAITING_DOCTOR, SessionContext.empty(), Replies.doctorList(doctors));
    }

    private Step toDate(Clinic clinic, UUID patientId, SessionContext ctx, Doctor doctor, String intro) {
        String effectiveIntro = intro != null ? intro
                : ctx.rescheduleAppointmentId() != null ? Replies.rescheduleLine() : null;
        return Step.of(State.AWAITING_DATE, ctx,
                Replies.dateChoice(doctor.name(), bookableDates(clinic, doctor.id()),
                        LocalDate.now(clinic.zone()), effectiveIntro,
                        hasRescheduleAlternatives(clinic, patientId, ctx)));
    }

    private Step toDateFromContext(Clinic clinic, UUID patientId, SessionContext ctx) {
        Optional<Doctor> doctor = parseUuid(ctx.doctorId()).flatMap(d -> clinics.findDoctor(clinic.id(), d));
        if (doctor.isPresent()) {
            return toDate(clinic, patientId, ctx, doctor.get(), null);
        }
        // A reschedule whose doctor went inactive mid-flow offers the
        // same-specialization alternatives instead of dropping the original.
        return ctx.rescheduleAppointmentId() != null
                ? showRescheduleDoctors(clinic, patientId, ctx)
                : startBooking(clinic, patientId);
    }

    private Step toWindows(Clinic clinic, UUID patientId, SessionContext ctx) {
        Optional<Doctor> doctor = parseUuid(ctx.doctorId()).flatMap(d -> clinics.findDoctor(clinic.id(), d));
        if (doctor.isEmpty() || ctx.date() == null) {
            return ctx.rescheduleAppointmentId() != null
                    ? toDateFromContext(clinic, patientId, ctx.withWindow(null))
                    : startBooking(clinic, patientId);
        }
        LocalDate date = LocalDate.parse(ctx.date());
        List<SlotWindow> open = openWindows(clinic, doctor.get().id(), date);
        if (open.isEmpty()) {
            return Step.of(State.AWAITING_DATE, ctx.withDate(null).withWindow(null),
                    Replies.dateChoice(doctor.get().name(), bookableDates(clinic, doctor.get().id()),
                            LocalDate.now(clinic.zone()),
                            Replies.noSlotsLine(date), hasRescheduleAlternatives(clinic, patientId, ctx)));
        }
        return Step.of(State.AWAITING_WINDOW, ctx.withWindow(null),
                Replies.windowList(doctor.get().name(), date, open));
    }

    private Step toConfirm(Clinic clinic, SessionContext ctx, SlotWindow window) {
        String doctorName = clinics.findDoctor(clinic.id(), window.doctorId()).map(Doctor::name).orElse("Doctor");
        return Step.of(State.AWAITING_CONFIRM, ctx,
                Replies.confirm(doctorName, window.date(), window.start(), window.end(),
                        ctx.rescheduleAppointmentId() != null));
    }

    /** Rebuild the current state prompt after invalid input. */
    private Step promptFor(Clinic clinic, UUID patientId, State state, SessionContext ctx) {
        return switch (state) {
            case AWAITING_DOCTOR -> ctx.rescheduleAppointmentId() != null
                    ? showRescheduleDoctors(clinic, patientId, ctx)
                    : startBooking(clinic, patientId);
            case AWAITING_DATE -> toDateFromContext(clinic, patientId, ctx);
            case AWAITING_WINDOW -> toWindows(clinic, patientId, ctx);
            case AWAITING_NAME_CONFIRM -> Step.of(state, ctx, Replies.nameAsk());
            case AWAITING_NAME_INPUT -> Step.of(state, ctx, Replies.nameAsk());
            case AWAITING_CONFIRM -> parseUuid(ctx.windowId())
                    .flatMap(w -> booking.findWindow(clinic.id(), w))
                    .map(w -> toConfirm(clinic, ctx, w))
                    .orElseGet(() -> toWindows(clinic, patientId, ctx.withWindow(null)));
            default -> Step.of(State.IDLE, SessionContext.empty(), Replies.menu(clinic));
        };
    }

    private Step reprompt(Clinic clinic, UUID patientId, State state, SessionContext ctx, OutMsg prefix) {
        return promptFor(clinic, patientId, state, ctx).withPrefix(prefix);
    }

    // ------------------------------------------------------------------ reschedule (issue #17)

    private Step startReschedule(Clinic clinic, UUID patientId, String id) {
        return uuidAfter(id, "resched_")
                .map(apptId -> startReschedule(clinic, patientId, apptId))
                .orElseGet(() -> staleReschedule(clinic));
    }

    /**
     * Enter the booking flow for an affected appointment: original doctor
     * preselected straight to the date step, with same-specialization
     * alternatives behind the change_doctor row where supported. A stale or
     * duplicate tap (not RESCHEDULE_REQUIRED for this patient/clinic) changes
     * nothing and gets a clear reply plus the menu. The original appointment
     * is not touched here at all — only confirm swaps it, atomically.
     */
    private Step startReschedule(Clinic clinic, UUID patientId, UUID appointmentId) {
        Optional<ReschedulableAppointment> appt =
                booking.findRescheduleRequired(clinic.id(), patientId, appointmentId);
        if (appt.isEmpty()) {
            return staleReschedule(clinic);
        }
        List<Doctor> choices = rescheduleChoices(clinic, appt.get());
        if (choices.isEmpty()) {
            return Step.of(State.IDLE, SessionContext.empty(),
                    Replies.rescheduleUnavailable(), Replies.menu(clinic));
        }
        SessionContext ctx = SessionContext.empty().withRescheduleAppointment(appt.get().id());
        Doctor first = choices.get(0);
        if (first.id().equals(appt.get().doctorId())) {
            return toDate(clinic, patientId, ctx.withDoctor(first.id()), first, null);
        }
        if (choices.size() == 1) { // Original doctor inactive: preselect the one alternative.
            return toDate(clinic, patientId, ctx.withDoctor(first.id()), first,
                    Replies.rescheduleWithAlternativeLine(appt.get().doctorName(), first.name()));
        }
        return Step.of(State.AWAITING_DOCTOR, ctx,
                Replies.rescheduleDoctorList(choices, appt.get().doctorId()));
    }

    /** Doctor choice while rescheduling: original doctor plus same-specialization alternatives. */
    private Step showRescheduleDoctors(Clinic clinic, UUID patientId, SessionContext ctx) {
        Optional<ReschedulableAppointment> appt = rescheduleAppointment(clinic, patientId, ctx);
        if (appt.isEmpty()) {
            return staleReschedule(clinic);
        }
        List<Doctor> choices = rescheduleChoices(clinic, appt.get());
        if (choices.isEmpty()) {
            return Step.of(State.IDLE, SessionContext.empty(),
                    Replies.rescheduleUnavailable(), Replies.menu(clinic));
        }
        if (choices.size() == 1) {
            Doctor only = choices.get(0);
            return toDate(clinic, patientId,
                    ctx.withDoctor(only.id()).withDate(null).withWindow(null), only, null)
                    .withPrefix(Replies.noAlternativeDoctors());
        }
        return Step.of(State.AWAITING_DOCTOR, ctx.withDate(null).withWindow(null),
                Replies.rescheduleDoctorList(choices, appt.get().doctorId()));
    }

    private Step staleReschedule(Clinic clinic) {
        return Step.of(State.IDLE, SessionContext.empty(),
                Replies.rescheduleGone(), Replies.menu(clinic));
    }

    /** The original appointment named by the context, if it still awaits reschedule. */
    private Optional<ReschedulableAppointment> rescheduleAppointment(Clinic clinic, UUID patientId,
                                                                     SessionContext ctx) {
        return parseUuid(ctx.rescheduleAppointmentId())
                .flatMap(apptId -> booking.findRescheduleRequired(clinic.id(), patientId, apptId));
    }

    /**
     * Doctors the patient may move to: the original doctor first when still
     * active, then active same-specialization alternatives (specialization
     * match is case-insensitive; a blank specialization supports no
     * alternatives).
     */
    private List<Doctor> rescheduleChoices(Clinic clinic, ReschedulableAppointment appt) {
        List<Doctor> active = clinics.findActiveDoctors(clinic.id());
        List<Doctor> choices = new ArrayList<>();
        active.stream().filter(d -> d.id().equals(appt.doctorId())).findFirst().ifPresent(choices::add);
        if (appt.specialization() != null && !appt.specialization().isBlank()) {
            active.stream()
                    .filter(d -> !d.id().equals(appt.doctorId()))
                    .filter(d -> d.specialization() != null
                            && d.specialization().trim().equalsIgnoreCase(appt.specialization().trim()))
                    .forEach(choices::add);
        }
        return choices;
    }

    private boolean hasRescheduleAlternatives(Clinic clinic, UUID patientId, SessionContext ctx) {
        return ctx.rescheduleAppointmentId() != null
                && rescheduleAppointment(clinic, patientId, ctx)
                        .map(appt -> rescheduleChoices(clinic, appt).size() > 1)
                        .orElse(false);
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
        boolean cancelled = apptId.isPresent() && bookingService.cancel(clinic.id(), patientId, apptId.get());
        return Step.of(State.IDLE, SessionContext.empty(),
                cancelled ? Replies.cancelled() : Replies.appointmentGone(), Replies.menu(clinic));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Dates in the booking horizon (today plus the next BOOKING_DAYS - 1
     * days, clinic-local) that have at least one bookable window for the
     * doctor (issue #32). Today only counts while a window is still to end,
     * so weekly-off days, holidays, fully-booked days and a today whose
     * windows have all passed are simply not offered.
     */
    private List<LocalDate> bookableDates(Clinic clinic, UUID doctorId) {
        LocalDate today = LocalDate.now(clinic.zone());
        return booking.findBookableDates(clinic.id(), doctorId, today,
                today.plusDays(BOOKING_DAYS - 1L), LocalTime.now(clinic.zone()));
    }

    /** True when the window is entirely in the past in clinic-local time. */
    private static boolean isPast(Clinic clinic, SlotWindow window) {
        LocalDate today = LocalDate.now(clinic.zone());
        return window.date().isBefore(today)
                || (window.date().equals(today) && !window.end().isAfter(LocalTime.now(clinic.zone())));
    }

    private static Optional<LocalDate> parseDate(String iso) {
        try {
            return Optional.of(LocalDate.parse(iso));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private List<SlotWindow> openWindows(Clinic clinic, UUID doctorId, LocalDate date) {
        if (date.isBefore(LocalDate.now(clinic.zone()))) {
            return List.of();
        }
        List<SlotWindow> all = booking.findOpenWindows(clinic.id(), doctorId, date);
        // Past windows today are not offered (issue #32): a window counts
        // only while it has not ended yet in clinic-local time.
        return all.stream().filter(w -> !isPast(clinic, w)).toList();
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
