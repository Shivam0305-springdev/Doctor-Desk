package com.shivam.doctordesk.infrastructure.persistence;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.shivam.doctordesk.booking.AppointmentStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Patient cancellation against H2 (PostgreSQL mode), issue #15: cancelling
 * from the doctor-unavailability notice targets a {@code RESCHEDULE_REQUIRED}
 * appointment, which must cancel and return its seat exactly once, while
 * duplicate/stale taps change nothing. DDL mirrors the columns and the
 * status check constraint of migrations V2 + V5 that {@code cancel} touches;
 * Flyway stays disabled, matching the existing test setup.
 */
class BookingRepositoryCancelTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID OTHER_CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final UUID PATIENT = UUID.randomUUID();
    private static final UUID OTHER_PATIENT = UUID.randomUUID();

    private JdbcClient jdbc;
    private BookingRepository booking;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:booking-cancel-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        booking = new BookingRepository(jdbc);
        jdbc.sql("""
                CREATE TABLE t_slot_windows (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    slot_date DATE NOT NULL, window_code VARCHAR(30) NOT NULL,
                    start_time TIME NOT NULL, end_time TIME NOT NULL,
                    capacity INT NOT NULL DEFAULT 4, booked_count INT NOT NULL DEFAULT 0,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    is_available BOOLEAN NOT NULL DEFAULT TRUE,
                    status VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE',
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    patient_id UUID, slot_window_id UUID NOT NULL, queue_position INT,
                    expected_time_note VARCHAR(120),
                    status VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_appointment_status
                        CHECK (status IN ('BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
                                          'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW')))
                """).update();
    }

    @ParameterizedTest
    @EnumSource(value = AppointmentStatus.class,
            names = {"BOOKED_EXPECTED", "CONFIRMED", "RESCHEDULE_REQUIRED"})
    void cancellableAppointmentCancelsAndReturnsSeatExactlyOnce(AppointmentStatus status) {
        UUID window = window(2);
        UUID appointment = appointment(window, PATIENT, status);

        assertThat(booking.cancel(CLINIC, PATIENT, appointment)).isTrue();
        assertThat(statusOf(appointment)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(window)).isEqualTo(1);

        // Duplicate button delivery: no second seat return, nothing changes.
        assertThat(booking.cancel(CLINIC, PATIENT, appointment)).isFalse();
        assertThat(statusOf(appointment)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(window)).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = AppointmentStatus.class,
            names = {"OVERFLOW_REVIEW", "CANCELLED", "COMPLETED", "NO_SHOW"})
    void staleAppointmentIsNotModifiedAndSeatIsUntouched(AppointmentStatus status) {
        UUID window = window(2);
        UUID appointment = appointment(window, PATIENT, status);

        assertThat(booking.cancel(CLINIC, PATIENT, appointment)).isFalse();
        assertThat(statusOf(appointment)).isEqualTo(status);
        assertThat(bookedCount(window)).isEqualTo(2);
    }

    @Test
    void anotherPatientOrClinicCannotCancelRescheduleRequiredAppointment() {
        UUID window = window(1);
        UUID appointment = appointment(window, PATIENT, AppointmentStatus.RESCHEDULE_REQUIRED);

        assertThat(booking.cancel(CLINIC, OTHER_PATIENT, appointment)).isFalse();
        assertThat(booking.cancel(OTHER_CLINIC, PATIENT, appointment)).isFalse();
        assertThat(booking.cancel(CLINIC, PATIENT, UUID.randomUUID())).isFalse();
        assertThat(statusOf(appointment)).isEqualTo(AppointmentStatus.RESCHEDULE_REQUIRED);
        assertThat(bookedCount(window)).isEqualTo(1);

        // The owning patient in the owning clinic still can.
        assertThat(booking.cancel(CLINIC, PATIENT, appointment)).isTrue();
        assertThat(statusOf(appointment)).isEqualTo(AppointmentStatus.CANCELLED);
        assertThat(bookedCount(window)).isZero();
    }

    // ---------- seed / read helpers ----------

    private UUID window(int bookedCount) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count, is_active, is_available, status)
                        VALUES (:id, :c, :d, :date, 'MORNING', :start, :end, 4, :booked,
                                FALSE, FALSE, 'BLOCKED')
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR)
                .param("date", LocalDate.of(2026, 12, 28))
                .param("start", LocalTime.of(10, 0)).param("end", LocalTime.of(11, 0))
                .param("booked", bookedCount)
                .update();
        return id;
    }

    private UUID appointment(UUID windowId, UUID patientId, AppointmentStatus status) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_appointment_master
                            (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position, status)
                        VALUES (:id, :c, :d, :p, :w, 1, :s)
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR)
                .param("p", patientId).param("w", windowId).param("s", status.name())
                .update();
        return id;
    }

    private AppointmentStatus statusOf(UUID appointmentId) {
        return AppointmentStatus.fromDb(jdbc.sql(
                        "SELECT status FROM t_appointment_master WHERE id = :id")
                .param("id", appointmentId).query(String.class).single());
    }

    private int bookedCount(UUID windowId) {
        return jdbc.sql("SELECT booked_count FROM t_slot_windows WHERE id = :id")
                .param("id", windowId).query(Integer.class).single();
    }
}
