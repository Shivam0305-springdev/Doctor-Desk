package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Taken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BookingServiceUnitTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID PATIENT = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID WINDOW = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 24);

    private BookingRepository repo;
    private BookingService service;

    @BeforeEach
    void setUp() {
        repo = mock(BookingRepository.class);
        service = new BookingService(repo);
    }

    private static SlotWindow window(UUID doctorId) {
        return new SlotWindow(WINDOW, doctorId, DATE, "W1", LocalTime.of(10, 0), LocalTime.of(11, 0), 6, 2);
    }

    @Test
    void missingWindowIsTreatedAsFull() {
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.empty());

        assertThat(service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A")).isInstanceOf(BookingService.Full.class);
        verify(repo, never()).takeSeat(any(), any(), any());
    }

    @Test
    void windowForAnotherDoctorIsTreatedAsFull() {
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(UUID.randomUUID())));

        assertThat(service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A")).isInstanceOf(BookingService.Full.class);
        verify(repo, never()).takeSeat(any(), any(), any());
    }

    @Test
    void existingAppointmentSameDoctorSameDayIsRejected() {
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
        when(repo.hasActiveAppointment(PATIENT, DOCTOR, DATE)).thenReturn(true);

        assertThat(service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A"))
                .isInstanceOf(BookingService.AlreadyBooked.class);
        verify(repo, never()).takeSeat(any(), any(), any());
    }

    @Test
    void noSeatLeftReturnsFullWithoutInsertingAppointment() {
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
        when(repo.takeSeat(CLINIC, DOCTOR, WINDOW)).thenReturn(Optional.empty());

        assertThat(service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A")).isInstanceOf(BookingService.Full.class);
        verify(repo, never()).insertAppointment(any(), any(), any(), any(), anyInt(), anyString());
    }

    @Test
    void bookedAppointmentGetsQueuePositionAndExpectedTime() {
        UUID appointmentId = UUID.randomUUID();
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
        // 60-minute window, 6 seats -> 10 minutes per patient; 3rd in queue -> 10:20
        when(repo.takeSeat(CLINIC, DOCTOR, WINDOW))
                .thenReturn(Optional.of(new Taken(3, 6, DATE, LocalTime.of(10, 0), LocalTime.of(11, 0))));
        String expectedNote = "Expected ~10:20 AM (subject to queue)";
        when(repo.insertAppointment(CLINIC, DOCTOR, PATIENT, WINDOW, 3, expectedNote)).thenReturn(appointmentId);

        BookingService.Result result = service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A");

        assertThat(result).isEqualTo(new BookingService.Booked(appointmentId, 3, expectedNote,
                DATE, LocalTime.of(10, 0), LocalTime.of(11, 0), "Dr A"));
    }

    @Test
    void zeroCapacityDoesNotDivideByZero() {
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
        when(repo.takeSeat(CLINIC, DOCTOR, WINDOW))
                .thenReturn(Optional.of(new Taken(1, 0, DATE, LocalTime.of(9, 0), LocalTime.of(10, 0))));
        when(repo.insertAppointment(any(), any(), any(), any(), anyInt(), anyString())).thenReturn(UUID.randomUUID());

        BookingService.Booked booked = (BookingService.Booked) service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A");

        assertThat(booked.expectedNote()).isEqualTo("Expected ~9:00 AM (subject to queue)");
    }
}
