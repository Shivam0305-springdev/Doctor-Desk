package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.shivam.doctordesk.infrastructure.persistence.BookingRepository;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;
import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.Taken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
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
        service = new BookingService(repo, mock(com.shivam.doctordesk.infrastructure.persistence.UnavailabilityAuditRepository.class));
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
        verify(repo, never()).insertAppointment(any(), any(), any(), any(), anyInt(), anyString(), any());
    }

    @Test
    void bookedAppointmentGetsQueuePositionAndExpectedTime() {
        UUID appointmentId = UUID.randomUUID();
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
        // 60-minute window, 6 seats -> 10 minutes per patient; 3rd in queue -> 10:20
        when(repo.takeSeat(CLINIC, DOCTOR, WINDOW))
                .thenReturn(Optional.of(new Taken(3, 6, DATE, LocalTime.of(10, 0), LocalTime.of(11, 0))));
        String expectedNote = "Expected ~10:20 AM (subject to queue)";
        when(repo.insertAppointment(CLINIC, DOCTOR, PATIENT, WINDOW, 3, expectedNote,
                AppointmentSource.WHATSAPP)).thenReturn(appointmentId);

        BookingService.Result result = service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A");

        assertThat(result).isEqualTo(new BookingService.Booked(appointmentId, 3, expectedNote,
                DATE, LocalTime.of(10, 0), LocalTime.of(11, 0), "Dr A"));
    }

    @Test
    void zeroCapacityDoesNotDivideByZero() {
        when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
        when(repo.takeSeat(CLINIC, DOCTOR, WINDOW))
                .thenReturn(Optional.of(new Taken(1, 0, DATE, LocalTime.of(9, 0), LocalTime.of(10, 0))));
        when(repo.insertAppointment(any(), any(), any(), any(), anyInt(), anyString(), any()))
                .thenReturn(UUID.randomUUID());

        BookingService.Booked booked = (BookingService.Booked) service.book(CLINIC, PATIENT, DOCTOR, WINDOW, "Dr A");

        assertThat(booked.expectedNote()).isEqualTo("Expected ~9:00 AM (subject to queue)");
    }

    /** Atomic reschedule of an affected appointment (issue #17). */
    @Nested
    class Reschedule {

        private static final UUID ORIGINAL = UUID.randomUUID();
        private static final UUID ORIGINAL_WINDOW = UUID.randomUUID();

        private void givenOriginalAwaitingReschedule() {
            when(repo.lockRescheduleRequiredWindow(CLINIC, PATIENT, ORIGINAL))
                    .thenReturn(Optional.of(ORIGINAL_WINDOW));
        }

        private BookingService.RescheduleResult reschedule() {
            return service.reschedule(CLINIC, PATIENT, ORIGINAL, DOCTOR, WINDOW, "Dr A");
        }

        @Test
        void staleOriginalIsRejectedBeforeBookingAnything() {
            when(repo.lockRescheduleRequiredWindow(CLINIC, PATIENT, ORIGINAL))
                    .thenReturn(Optional.empty());

            assertThat(reschedule()).isInstanceOf(BookingService.Stale.class);
            verify(repo, never()).takeSeat(any(), any(), any());
            verify(repo, never()).cancelRescheduleRequired(any(), any(), any(), any());
            verify(repo, never()).insertAppointment(any(), any(), any(), any(), anyInt(), anyString(), any());
        }

        @Test
        void unavailableReplacementLeavesOriginalUntouched() {
            givenOriginalAwaitingReschedule();
            when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.empty());

            assertThat(reschedule()).isInstanceOf(BookingService.Full.class);
            verify(repo, never()).takeSeat(any(), any(), any());
            verify(repo, never()).cancelRescheduleRequired(any(), any(), any(), any());
            verify(repo, never()).insertAppointment(any(), any(), any(), any(), anyInt(), anyString(), any());
        }

        @Test
        void replacementWindowForAnotherDoctorLeavesOriginalUntouched() {
            givenOriginalAwaitingReschedule();
            when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(UUID.randomUUID())));

            assertThat(reschedule()).isInstanceOf(BookingService.Full.class);
            verify(repo, never()).cancelRescheduleRequired(any(), any(), any(), any());
        }

        @Test
        void existingSameDayAppointmentLeavesOriginalUntouched() {
            givenOriginalAwaitingReschedule();
            when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
            when(repo.hasActiveAppointment(PATIENT, DOCTOR, DATE)).thenReturn(true);

            assertThat(reschedule()).isInstanceOf(BookingService.AlreadyBooked.class);
            verify(repo, never()).takeSeat(any(), any(), any());
            verify(repo, never()).cancelRescheduleRequired(any(), any(), any(), any());
        }

        @Test
        void fullReplacementWindowLeavesOriginalUntouched() {
            givenOriginalAwaitingReschedule();
            when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
            when(repo.takeSeat(CLINIC, DOCTOR, WINDOW)).thenReturn(Optional.empty());

            assertThat(reschedule()).isInstanceOf(BookingService.Full.class);
            verify(repo, never()).cancelRescheduleRequired(any(), any(), any(), any());
            verify(repo, never()).insertAppointment(any(), any(), any(), any(), anyInt(), anyString(), any());
        }

        @Test
        void successTakesSeatThenCancelsOriginalThenInsertsReplacement() {
            givenOriginalAwaitingReschedule();
            when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
            when(repo.takeSeat(CLINIC, DOCTOR, WINDOW))
                    .thenReturn(Optional.of(new Taken(3, 6, DATE, LocalTime.of(10, 0), LocalTime.of(11, 0))));
            when(repo.cancelRescheduleRequired(CLINIC, PATIENT, ORIGINAL, ORIGINAL_WINDOW))
                    .thenReturn(true);
            UUID replacementId = UUID.randomUUID();
            String expectedNote = "Expected ~10:20 AM (subject to queue)";
            when(repo.insertAppointment(CLINIC, DOCTOR, PATIENT, WINDOW, 3, expectedNote,
                    AppointmentSource.WHATSAPP)).thenReturn(replacementId);

            BookingService.RescheduleResult result = reschedule();

            assertThat(result).isEqualTo(new BookingService.Rescheduled(
                    new BookingService.Booked(replacementId, 3, expectedNote,
                            DATE, LocalTime.of(10, 0), LocalTime.of(11, 0), "Dr A")));
            // The original is cancelled only after the replacement seat is
            // secured, and the replacement row is inserted last, all in the
            // one @Transactional method.
            InOrder order = inOrder(repo);
            order.verify(repo).lockRescheduleRequiredWindow(CLINIC, PATIENT, ORIGINAL);
            order.verify(repo).takeSeat(CLINIC, DOCTOR, WINDOW);
            order.verify(repo).cancelRescheduleRequired(CLINIC, PATIENT, ORIGINAL, ORIGINAL_WINDOW);
            order.verify(repo).insertAppointment(CLINIC, DOCTOR, PATIENT, WINDOW, 3, expectedNote,
                    AppointmentSource.WHATSAPP);
            verify(repo, never()).releaseSeat(any());
        }

        @Test
        void originalTurningStaleAfterSeatTakenReleasesSeatAndInsertsNothing() {
            givenOriginalAwaitingReschedule();
            when(repo.findWindow(CLINIC, WINDOW)).thenReturn(Optional.of(window(DOCTOR)));
            when(repo.takeSeat(CLINIC, DOCTOR, WINDOW))
                    .thenReturn(Optional.of(new Taken(3, 6, DATE, LocalTime.of(10, 0), LocalTime.of(11, 0))));
            when(repo.cancelRescheduleRequired(CLINIC, PATIENT, ORIGINAL, ORIGINAL_WINDOW))
                    .thenReturn(false);

            assertThat(reschedule()).isInstanceOf(BookingService.Stale.class);
            verify(repo).releaseSeat(WINDOW);
            verify(repo, never()).insertAppointment(any(), any(), any(), any(), anyInt(), anyString(), any());
        }
    }
}
