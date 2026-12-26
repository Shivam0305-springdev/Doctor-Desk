package com.shivam.doctordesk.infrastructure.persistence;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.shivam.doctordesk.booking.SlotWindowStatus;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.DoctorUnavailability;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Kind;
import com.shivam.doctordesk.infrastructure.persistence.DoctorUnavailabilityRepository.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Repository tests against H2 (PostgreSQL mode) with DDL mirroring migration
 * V5's tables/constraints. The migration file itself is covered by
 * {@link DoctorUnavailabilityMigrationUnitTests}; Flyway stays disabled in
 * tests, matching the existing test setup.
 */
class DoctorUnavailabilityPersistenceTests {

    private static final UUID CLINIC = UUID.randomUUID();
    private static final UUID DOCTOR = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);

    private JdbcClient jdbc;
    private DoctorUnavailabilityRepository unavailability;
    private BookingRepository booking;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:unavailability-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        unavailability = new DoctorUnavailabilityRepository(jdbc);
        booking = new BookingRepository(jdbc);

        jdbc.sql("CREATE TABLE t_clinic_master (id UUID PRIMARY KEY)").update();
        jdbc.sql("CREATE TABLE t_doctor_master (id UUID PRIMARY KEY, clinic_id UUID NOT NULL)").update();
        jdbc.sql("""
                CREATE TABLE t_doctor_unavailability (
                    id UUID PRIMARY KEY,
                    clinic_id UUID NOT NULL,
                    doctor_id UUID NOT NULL,
                    unavailable_date DATE NOT NULL,
                    from_time TIME,
                    to_time TIME,
                    kind VARCHAR(20) NOT NULL DEFAULT 'BREAK',
                    reason_internal VARCHAR(500),
                    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
                    created_by VARCHAR(100),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT chk_unavailability_kind CHECK (kind IN ('BREAK', 'LEAVE')),
                    CONSTRAINT chk_unavailability_status CHECK (status IN ('DRAFT', 'CONFIRMED', 'NOTIFIED', 'CLOSED')),
                    CONSTRAINT chk_unavailability_time_range CHECK (
                        (from_time IS NULL AND to_time IS NULL)
                        OR (from_time IS NOT NULL AND to_time IS NOT NULL AND from_time < to_time))
                )
                """).update();
        jdbc.sql("""
                CREATE TABLE t_slot_windows (
                    id UUID PRIMARY KEY,
                    clinic_id UUID NOT NULL,
                    doctor_id UUID NOT NULL,
                    slot_date DATE NOT NULL,
                    window_code VARCHAR(30) NOT NULL,
                    start_time TIME NOT NULL,
                    end_time TIME NOT NULL,
                    capacity INT NOT NULL DEFAULT 4,
                    booked_count INT NOT NULL DEFAULT 0,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    is_available BOOLEAN NOT NULL DEFAULT TRUE,
                    status VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE',
                    CONSTRAINT chk_slot_window_status
                        CHECK (status IN ('AVAILABLE', 'BLOCKED', 'UNAVAILABLE', 'CANCELLED')),
                    CONSTRAINT chk_slot_window_availability
                        CHECK ((is_available = TRUE AND status = 'AVAILABLE')
                            OR (is_available = FALSE AND status <> 'AVAILABLE'))
                )
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID PRIMARY KEY,
                    clinic_id UUID NOT NULL,
                    doctor_id UUID NOT NULL,
                    status VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
                    CONSTRAINT chk_appointment_status
                        CHECK (status IN ('BOOKED_EXPECTED', 'OVERFLOW_REVIEW', 'CONFIRMED',
                                          'RESCHEDULE_REQUIRED', 'CANCELLED', 'COMPLETED', 'NO_SHOW'))
                )
                """).update();

        jdbc.sql("INSERT INTO t_clinic_master (id) VALUES (:id)").param("id", CLINIC).update();
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id) VALUES (:id, :c)")
                .param("id", DOCTOR).param("c", CLINIC).update();
    }

    @Test
    void fullDayRecordIsStoredWithNullTimeRange() {
        DoctorUnavailability saved = unavailability.insert(CLINIC, DOCTOR, DATE, null, null,
                Kind.LEAVE, "family function", "receptionist-1");

        assertThat(saved.id()).isNotNull();
        assertThat(saved.isFullDay()).isTrue();
        assertThat(saved.fromTime()).isNull();
        assertThat(saved.toTime()).isNull();
        assertThat(saved.kind()).isEqualTo(Kind.LEAVE);
        assertThat(saved.status()).isEqualTo(Status.DRAFT);
        assertThat(saved.reasonInternal()).isEqualTo("family function");
        assertThat(saved.createdBy()).isEqualTo("receptionist-1");
        assertThat(saved.createdAt()).isNotNull();
        assertThat(saved.covers(LocalTime.of(9, 0))).isTrue();
        assertThat(saved.covers(LocalTime.of(23, 59))).isTrue();

        assertThat(unavailability.findById(CLINIC, saved.id())).contains(saved);
        assertThat(unavailability.findById(UUID.randomUUID(), saved.id())).isEmpty();
    }

    @Test
    void partialRangeCoversOnlyItsWindowAndStatusTransitionsPersist() {
        DoctorUnavailability saved = unavailability.insert(CLINIC, DOCTOR, DATE,
                LocalTime.of(10, 0), LocalTime.of(12, 0), Kind.BREAK, null, null);

        assertThat(saved.isFullDay()).isFalse();
        assertThat(saved.covers(LocalTime.of(9, 59))).isFalse();
        assertThat(saved.covers(LocalTime.of(10, 0))).isTrue();
        assertThat(saved.covers(LocalTime.of(11, 59))).isTrue();
        assertThat(saved.covers(LocalTime.of(12, 0))).isFalse();

        assertThat(unavailability.findForDoctorOnDate(CLINIC, DOCTOR, DATE)).hasSize(1);
        assertThat(unavailability.findForDoctorOnDate(CLINIC, DOCTOR, DATE.plusDays(1))).isEmpty();
        assertThat(unavailability.findOpenForDoctorOnDate(CLINIC, DOCTOR, DATE)).hasSize(1);

        assertThat(unavailability.updateStatus(CLINIC, saved.id(), Status.NOTIFIED)).isTrue();
        assertThat(unavailability.findById(CLINIC, saved.id()))
                .get().extracting(DoctorUnavailability::status).isEqualTo(Status.NOTIFIED);
        assertThat(unavailability.findOpenForDoctorOnDate(CLINIC, DOCTOR, DATE)).hasSize(1);

        assertThat(unavailability.updateStatus(CLINIC, saved.id(), Status.CLOSED)).isTrue();
        assertThat(unavailability.findOpenForDoctorOnDate(CLINIC, DOCTOR, DATE)).isEmpty();
        assertThat(unavailability.findForDoctorOnDate(CLINIC, DOCTOR, DATE)).hasSize(1);

        assertThat(unavailability.updateStatus(CLINIC, UUID.randomUUID(), Status.CLOSED)).isFalse();
    }

    @Test
    void invalidTimeRangesAreRejectedBeforeInsert() {
        assertThatThrownBy(() -> unavailability.insert(CLINIC, DOCTOR, DATE,
                LocalTime.of(10, 0), null, Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unavailability.insert(CLINIC, DOCTOR, DATE,
                null, LocalTime.of(12, 0), Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unavailability.insert(CLINIC, DOCTOR, DATE,
                LocalTime.of(12, 0), LocalTime.of(10, 0), Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unavailability.insert(CLINIC, DOCTOR, DATE,
                LocalTime.of(10, 0), LocalTime.of(10, 0), Kind.BREAK, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(unavailability.findForDoctorOnDate(CLINIC, DOCTOR, DATE)).isEmpty();
    }

    @Test
    void databaseConstraintsRejectInvalidKindStatusAndHalfRange() {
        assertThatThrownBy(() -> rawUnavailabilityInsert("HOLIDAY", "DRAFT", null, null))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawUnavailabilityInsert("BREAK", "SENT", null, null))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawUnavailabilityInsert("BREAK", "DRAFT", LocalTime.of(10, 0), null))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawUnavailabilityInsert("BREAK", "DRAFT",
                LocalTime.of(12, 0), LocalTime.of(10, 0)))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void appointmentPersistenceAcceptsRescheduleRequiredAndRejectsUnknownStatus() {
        jdbc.sql("INSERT INTO t_appointment_master (id, clinic_id, doctor_id, status) VALUES (:id, :c, :d, :s)")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", DOCTOR)
                .param("s", "RESCHEDULE_REQUIRED").update();
        jdbc.sql("INSERT INTO t_appointment_master (id, clinic_id, doctor_id, status) VALUES (:id, :c, :d, :s)")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", DOCTOR)
                .param("s", "BOOKED_EXPECTED").update();

        assertThatThrownBy(() -> jdbc.sql(
                        "INSERT INTO t_appointment_master (id, clinic_id, doctor_id, status) VALUES (:id, :c, :d, :s)")
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", DOCTOR)
                .param("s", "BOGUS").update())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void blockedOrUnavailableWindowsAreNotOfferedForBooking() {
        UUID open = insertWindow("OPEN", true, true, SlotWindowStatus.AVAILABLE, 4, 1);
        UUID blocked = insertWindow("BLOCKED", true, false, SlotWindowStatus.BLOCKED, 4, 0);
        insertWindow("UNAVAILABLE", true, false, SlotWindowStatus.UNAVAILABLE, 4, 0);
        insertWindow("INACTIVE", false, true, SlotWindowStatus.AVAILABLE, 4, 0);
        insertWindow("FULL", true, true, SlotWindowStatus.AVAILABLE, 4, 4);

        assertThat(booking.findOpenWindows(CLINIC, DOCTOR, DATE))
                .extracting(w -> w.id()).containsExactly(open);
        assertThat(booking.findWindow(CLINIC, open)).get()
                .satisfies(w -> {
                    assertThat(w.available()).isTrue();
                    assertThat(w.status()).isEqualTo(SlotWindowStatus.AVAILABLE);
                    assertThat(w.acceptsBookings()).isTrue();
                });
        assertThat(booking.findWindow(CLINIC, blocked)).isEmpty();
    }

    @Test
    void slotWindowAvailabilityConstraintKeepsFlagAndStatusInSync() {
        assertThatThrownBy(() -> insertWindow("BAD1", true, true, SlotWindowStatus.BLOCKED, 4, 0))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> insertWindow("BAD2", true, false, SlotWindowStatus.AVAILABLE, 4, 0))
                .isInstanceOf(DataAccessException.class);
    }

    private void rawUnavailabilityInsert(String kind, String status, LocalTime from, LocalTime to) {
        jdbc.sql("""
                        INSERT INTO t_doctor_unavailability
                            (id, clinic_id, doctor_id, unavailable_date, from_time, to_time, kind, status)
                        VALUES (:id, :c, :d, :date, :from, :to, :kind, :status)
                        """)
                .param("id", UUID.randomUUID()).param("c", CLINIC).param("d", DOCTOR).param("date", DATE)
                .param("from", from, java.sql.Types.TIME).param("to", to, java.sql.Types.TIME)
                .param("kind", kind).param("status", status)
                .update();
    }

    private UUID insertWindow(String code, boolean active, boolean available,
                              SlotWindowStatus status, int capacity, int booked) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO t_slot_windows
                            (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
                             capacity, booked_count, is_active, is_available, status)
                        VALUES (:id, :c, :d, :date, :code, :start, :end, :cap, :booked, :active, :avail, :status)
                        """)
                .param("id", id).param("c", CLINIC).param("d", DOCTOR).param("date", DATE)
                .param("code", code).param("start", LocalTime.of(10, 0)).param("end", LocalTime.of(11, 0))
                .param("cap", capacity).param("booked", booked)
                .param("active", active).param("avail", available).param("status", status.name())
                .update();
        return id;
    }
}
