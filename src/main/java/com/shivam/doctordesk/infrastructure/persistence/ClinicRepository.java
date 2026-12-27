package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ClinicRepository {

    public record Clinic(UUID id, String name, String phoneNumberId, String displayPhone, ZoneId zone, int slotMins) {
    }

    public record Doctor(UUID id, String name, String specialization) {
    }

    private final JdbcClient jdbc;

    public ClinicRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Clinic> findActiveByPhoneNumberId(String phoneNumberId) {
        return jdbc.sql("""
                        SELECT id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins
                        FROM t_clinic_master
                        WHERE wa_phone_number_id = :pnid AND is_active = TRUE
                        """)
                .param("pnid", phoneNumberId)
                .query(ClinicRepository::mapClinic)
                .optional();
    }

    /** An active clinic by id; empty for an unknown or deactivated clinic. */
    public Optional<Clinic> findActiveById(UUID clinicId) {
        return jdbc.sql("""
                        SELECT id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins
                        FROM t_clinic_master
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("c", clinicId)
                .query(ClinicRepository::mapClinic)
                .optional();
    }

    /** Every active clinic, for background jobs that sweep all clinics (issue #32). */
    public List<Clinic> findAllActive() {
        return jdbc.sql("""
                        SELECT id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins
                        FROM t_clinic_master
                        WHERE is_active = TRUE
                        ORDER BY name
                        """)
                .query(ClinicRepository::mapClinic)
                .list();
    }

    public List<Doctor> findActiveDoctors(UUID clinicId) {
        return jdbc.sql("""
                        SELECT id, name, specialization
                        FROM t_doctor_master
                        WHERE clinic_id = :c AND is_active = TRUE
                        ORDER BY name
                        """)
                .param("c", clinicId)
                .query(ClinicRepository::mapDoctor)
                .list();
    }

    /**
     * A doctor of the clinic whether active or not (portal schedule
     * management, issue #35: an inactive doctor's schedule can be edited
     * before reactivation; generation creates no windows while inactive).
     */
    public Optional<Doctor> findDoctorAnyState(UUID clinicId, UUID doctorId) {
        return jdbc.sql("""
                        SELECT id, name, specialization
                        FROM t_doctor_master
                        WHERE id = :d AND clinic_id = :c
                        """)
                .param("d", doctorId)
                .param("c", clinicId)
                .query(ClinicRepository::mapDoctor)
                .optional();
    }

    public Optional<Doctor> findDoctor(UUID clinicId, UUID doctorId) {
        return jdbc.sql("""
                        SELECT id, name, specialization
                        FROM t_doctor_master
                        WHERE id = :d AND clinic_id = :c AND is_active = TRUE
                        """)
                .param("d", doctorId)
                .param("c", clinicId)
                .query(ClinicRepository::mapDoctor)
                .optional();
    }

    private static Clinic mapClinic(ResultSet rs, int rowNum) throws SQLException {
        return new Clinic(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("wa_phone_number_id"),
                rs.getString("wa_display_phone"),
                ZoneId.of(rs.getString("timezone")),
                rs.getInt("slot_duration_mins"));
    }

    private static Doctor mapDoctor(ResultSet rs, int rowNum) throws SQLException {
        return new Doctor(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("specialization"));
    }
}
