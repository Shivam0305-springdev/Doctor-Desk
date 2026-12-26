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

@Service
public class BookingService {

    public sealed interface Result permits Booked, Full, AlreadyBooked {
    }

    public record Booked(UUID appointmentId, int queuePosition, String expectedNote,
                         LocalDate date, LocalTime start, LocalTime end, String doctorName) implements Result {
    }

    public record Full() implements Result {
    }

    public record AlreadyBooked() implements Result {
    }

    private final BookingRepository booking;

    public BookingService(BookingRepository booking) {
        this.booking = booking;
    }

    @Transactional
    public Result book(UUID clinicId, UUID patientId, UUID doctorId, UUID windowId, String doctorName) {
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
        Taken t = taken.get();

        int queuePosition = t.bookedCount();
        long windowMins = Duration.between(t.start(), t.end()).toMinutes();
        long perPatient = Math.max(1, windowMins / Math.max(1, t.capacity()));
        LocalTime expected = t.start().plusMinutes(perPatient * (queuePosition - 1L));
        String note = "Expected ~" + expected.format(Fmt.TIME) + " (subject to queue)";

        UUID appointmentId = booking.insertAppointment(clinicId, doctorId, patientId, windowId, queuePosition, note);
        return new Booked(appointmentId, queuePosition, note, t.date(), t.start(), t.end(), doctorName);
    }
}
