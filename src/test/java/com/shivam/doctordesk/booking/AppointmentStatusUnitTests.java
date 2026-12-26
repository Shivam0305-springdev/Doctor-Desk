package com.shivam.doctordesk.booking;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.BookingRepository.SlotWindow;

import static org.assertj.core.api.Assertions.assertThat;

class AppointmentStatusUnitTests {

    @Test
    void rescheduleRequiredIsPartOfTheStatusModel() {
        assertThat(AppointmentStatus.fromDb("RESCHEDULE_REQUIRED"))
                .isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(AppointmentStatus.RESCHEDULE_REQUIRED.requiresPatientAction()).isTrue();
    }

    @Test
    void existingActiveStatusBehaviourIsUnchanged() {
        assertThat(AppointmentStatus.BOOKED_EXPECTED.isActive()).isTrue();
        assertThat(AppointmentStatus.CONFIRMED.isActive()).isTrue();
        assertThat(AppointmentStatus.OVERFLOW_REVIEW.isActive()).isFalse();
        assertThat(AppointmentStatus.RESCHEDULE_REQUIRED.isActive()).isFalse();
        assertThat(AppointmentStatus.CANCELLED.isActive()).isFalse();
        assertThat(AppointmentStatus.COMPLETED.isActive()).isFalse();
        assertThat(AppointmentStatus.NO_SHOW.isActive()).isFalse();
    }

    @Test
    void cancellableIncludesRescheduleRequiredButNotStaleStatuses() {
        // Issue #15: the unavailability notice's cancel button targets a
        // RESCHEDULE_REQUIRED appointment, which is not "active" but must
        // still be cancellable so its seat is returned.
        assertThat(AppointmentStatus.BOOKED_EXPECTED.isCancellable()).isTrue();
        assertThat(AppointmentStatus.CONFIRMED.isCancellable()).isTrue();
        assertThat(AppointmentStatus.RESCHEDULE_REQUIRED.isCancellable()).isTrue();
        assertThat(AppointmentStatus.RESCHEDULE_REQUIRED.isActive()).isFalse();
        assertThat(AppointmentStatus.OVERFLOW_REVIEW.isCancellable()).isFalse();
        assertThat(AppointmentStatus.CANCELLED.isCancellable()).isFalse();
        assertThat(AppointmentStatus.COMPLETED.isCancellable()).isFalse();
        assertThat(AppointmentStatus.NO_SHOW.isCancellable()).isFalse();
    }

    @Test
    void onlyRescheduleRequiredRequiresPatientAction() {
        for (AppointmentStatus status : AppointmentStatus.values()) {
            assertThat(status.requiresPatientAction())
                    .isEqualTo(status == AppointmentStatus.RESCHEDULE_REQUIRED);
        }
        assertThat(AppointmentStatus.fromDb(null)).isNull();
    }

    @Test
    void slotWindowStatusAvailability() {
        assertThat(SlotWindowStatus.AVAILABLE.isAvailable()).isTrue();
        assertThat(SlotWindowStatus.BLOCKED.isAvailable()).isFalse();
        assertThat(SlotWindowStatus.UNAVAILABLE.isAvailable()).isFalse();
        assertThat(SlotWindowStatus.CANCELLED.isAvailable()).isFalse();
        assertThat(SlotWindowStatus.fromDb("BLOCKED")).isEqualTo(SlotWindowStatus.BLOCKED);
        assertThat(SlotWindowStatus.fromDb(null)).isEqualTo(SlotWindowStatus.AVAILABLE);
    }

    @Test
    void slotWindowDefaultsToAvailableAndBlockedWindowRejectsBookings() {
        UUID id = UUID.randomUUID();
        UUID doctor = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 12, 28);

        SlotWindow open = new SlotWindow(id, doctor, date, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4, 1);
        assertThat(open.available()).isTrue();
        assertThat(open.status()).isEqualTo(SlotWindowStatus.AVAILABLE);
        assertThat(open.acceptsBookings()).isTrue();
        assertThat(open.seatsLeft()).isEqualTo(3);

        SlotWindow blocked = new SlotWindow(id, doctor, date, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4, 1, false, SlotWindowStatus.BLOCKED);
        assertThat(blocked.acceptsBookings()).isFalse();

        SlotWindow inconsistent = new SlotWindow(id, doctor, date, "MORNING_10_11",
                LocalTime.of(10, 0), LocalTime.of(11, 0), 4, 1, true, SlotWindowStatus.UNAVAILABLE);
        assertThat(inconsistent.acceptsBookings()).isFalse();
    }
}
