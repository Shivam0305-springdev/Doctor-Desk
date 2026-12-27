package com.shivam.doctordesk.booking;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shivam.doctordesk.common.Fmt;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Taken;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository;
import com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.EventType;

@Service
public class BookingService {

    public sealed interface Result permits Booked, Full, AlreadyBooked {
    }

    /**
     * Outcome of moving an affected appointment (issue #17). {@link Full} and
     * {@link AlreadyBooked} mean the replacement could not be booked and the
     * original appointment is untouched, so the patient can choose again;
     * {@link Stale} means the original is no longer
     * {@code RESCHEDULE_REQUIRED} for this patient/clinic (already rescheduled,
     * cancelled, completed, or not theirs) and nothing was changed.
     */
    public sealed interface RescheduleResult permits Rescheduled, Full, AlreadyBooked, Stale {
    }

    public record Booked(UUID appointmentId, int queuePosition, String expectedNote,
                         LocalDate date, LocalTime start, LocalTime end, String doctorName) implements Result {
    }

    /** Replacement booked and original cancelled, in one transaction. */
    public record Rescheduled(Booked booked) implements RescheduleResult {
    }

    public record Full() implements Result, RescheduleResult {
    }

    public record AlreadyBooked() implements Result, RescheduleResult {
    }

    public record Stale() implements RescheduleResult {
    }

    private final BookingRepository booking;
    private final UnavailabilityAuditRepository audit;

    public BookingService(BookingRepository booking, UnavailabilityAuditRepository audit) {
        this.booking = booking;
        this.audit = audit;
    }

    /**
     * Patient-initiated cancellation. When the appointment was notified
     * under a doctor unavailability, the response is audited against that
     * record (issue #24); a plain booking records nothing. Duplicate or
     * stale taps return false and audit nothing.
     */
    @Transactional
    public boolean cancel(UUID clinicId, UUID patientId, UUID appointmentId) {
        boolean cancelled = booking.cancel(clinicId, patientId, appointmentId);
        if (cancelled) {
            audit.recordPatientResponse(clinicId, appointmentId, EventType.PATIENT_CANCELLED);
        }
        return cancelled;
    }

    /** Patient booking from WhatsApp chat. */
    @Transactional
    public Result book(UUID clinicId, UUID patientId, UUID doctorId, UUID windowId, String doctorName) {
        return book(clinicId, patientId, doctorId, windowId, doctorName, AppointmentSource.WHATSAPP);
    }

    /**
     * Book one seat, recording where the booking came from (issue #34).
     * WhatsApp bookings and reception walk-ins share this exact path —
     * same window validation, same same-day duplicate check, same atomic
     * {@code takeSeat} — so the two channels compete for the same
     * capacity and can never overbook each other.
     */
    @Transactional
    public Result book(UUID clinicId, UUID patientId, UUID doctorId, UUID windowId, String doctorName,
                       AppointmentSource source) {
        Optional<SlotWindow> window = booking.findWindow(clinicId, windowId);
        if (window.isEmpty() || !window.get().doctorId().equals(doctorId) || !window.get().acceptsBookings()) {
            return new Full(); // The window is no longer valid/available; treat it as unavailable
        }
        if (booking.hasActiveAppointment(patientId, doctorId, window.get().date())) {
            return new AlreadyBooked();
        }

        // Atomic: capacity check and increment in one UPDATE
        Optional<Taken> taken = booking.takeSeat(clinicId, doctorId, windowId);
        if (taken.isEmpty()) {
            return new Full();
        }
        return insertBooked(clinicId, patientId, doctorId, windowId, doctorName, taken.get(), source);
    }

    /**
     * Move an affected ({@code RESCHEDULE_REQUIRED}) appointment to a new
     * window without ever risking the existing booking (issue #17).
     *
     * <p>One transaction, in this order: lock the original appointment row
     * (status-, patient- and clinic-guarded, so a stale or duplicate action
     * matches nothing and returns {@link Stale}); validate the replacement
     * window and take its seat atomically (a full/unavailable window or an
     * existing same-day appointment returns before any write, leaving the
     * original appointment and its seat unchanged); only then cancel the
     * original and return its old seat; finally insert the replacement. If
     * the insert fails, the transaction rolls the seat, the cancellation and
     * the seat return back with it, so the patient keeps the original
     * appointment. The original is therefore never cancelled for a
     * replacement that did not book, and on success the replacement booking
     * and the old seat's return commit together.
     */
    @Transactional
    public RescheduleResult reschedule(UUID clinicId, UUID patientId, UUID originalAppointmentId,
                                       UUID doctorId, UUID windowId, String doctorName) {
        Optional<UUID> originalWindowId =
                booking.lockRescheduleRequiredWindow(clinicId, patientId, originalAppointmentId);
        if (originalWindowId.isEmpty()) {
            return new Stale(); // Already rescheduled/cancelled/completed, or not this patient's.
        }

        Optional<SlotWindow> window = booking.findWindow(clinicId, windowId);
        if (window.isEmpty() || !window.get().doctorId().equals(doctorId) || !window.get().acceptsBookings()) {
            return new Full(); // Replacement unavailable; the original stays exactly as it was.
        }
        if (booking.hasActiveAppointment(patientId, doctorId, window.get().date())) {
            return new AlreadyBooked();
        }

        // Atomic: capacity check and increment in one UPDATE. Until a seat is
        // secured the original appointment is not touched.
        Optional<Taken> taken = booking.takeSeat(clinicId, doctorId, windowId);
        if (taken.isEmpty()) {
            return new Full();
        }

        if (!booking.cancelRescheduleRequired(clinicId, patientId, originalAppointmentId,
                originalWindowId.get())) {
            // Defensive: the row lock above makes this unreachable in one
            // transaction, but if the guarded cancel matched nothing, hand the
            // replacement seat back and report stale instead of double-booking.
            booking.releaseSeat(windowId);
            return new Stale();
        }

        Booked booked = insertBooked(clinicId, patientId, doctorId, windowId, doctorName, taken.get(),
                AppointmentSource.WHATSAPP);
        // Patient response audit (issue #24), same transaction as the move.
        audit.recordPatientResponse(clinicId, originalAppointmentId, EventType.PATIENT_RESCHEDULED);
        return new Rescheduled(booked);
    }

    private Booked insertBooked(UUID clinicId, UUID patientId, UUID doctorId, UUID windowId,
                                String doctorName, Taken t, AppointmentSource source) {
        int queuePosition = t.bookedCount();
        long windowMins = Duration.between(t.start(), t.end()).toMinutes();
        long perPatient = Math.max(1, windowMins / Math.max(1, t.capacity()));
        LocalTime expected = t.start().plusMinutes(perPatient * (queuePosition - 1L));
        String note = "Expected ~" + expected.format(Fmt.TIME) + " (subject to queue)";

        UUID appointmentId = booking.insertAppointment(clinicId, doctorId, patientId, windowId, queuePosition, note,
                source);
        return new Booked(appointmentId, queuePosition, note, t.date(), t.start(), t.end(), doctorName);
    }
}
