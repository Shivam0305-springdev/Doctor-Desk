package com.shivam.doctordesk.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.shivam.doctordesk.common.Phone;

/**
 * Persistence for the clinic-portal patient directory and clinic
 * settings (issue #38): patient search/detail/history, staff patient
 * edits, duplicate merge, the clinic profile (address/city/contact/fee/
 * services/FAQ with its monotonic {@code profile_version}), CSV export
 * rows, the opt-out gate every outbound flow checks, and the DPDP audit
 * trail (migration V19).
 *
 * <p>Every query is clinic-scoped: the clinic id always comes from the
 * caller's JWT (or, for WhatsApp flows, from the clinic the webhook
 * resolved), never from a request body, so another clinic's patient id
 * simply matches nothing and answers 404. SQL runs unchanged on
 * PostgreSQL and on the H2 (PostgreSQL mode) test database, like the
 * rest of the persistence layer: no {@code RETURNING}, no
 * {@code ON CONFLICT}.
 */
@Repository
public class PortalDirectoryRepository {

    /** One patient with directory aggregates (appointment count, last visit). */
    public record PatientRow(UUID id, UUID clinicId, String phoneE164, String fullName,
                             String nameSource, String notes, boolean optedOut,
                             Instant optedOutAt, String optOutSource,
                             long appointmentCount, LocalDate lastAppointmentDate,
                             Instant createdAt, Instant updatedAt) {
    }

    /** One appointment in a patient's history. */
    public record HistoryRow(UUID id, UUID doctorId, String doctorName, LocalDate date,
                             LocalTime startTime, LocalTime endTime, String status,
                             String source, Integer queuePosition, String notes,
                             Instant createdAt) {
    }

    /** The clinic profile row: identity, settings and AI-context fields. */
    public record ClinicProfileRow(UUID id, String name, String timezone, String displayPhone,
                                   int slotDurationMins, String address, String city,
                                   String contactPhone, String contactEmail,
                                   Long consultationFeePaise, String servicesJson,
                                   String faqJson, long profileVersion,
                                   Instant profileUpdatedAt) {
    }

    /** One appointment row for the CSV export. */
    public record AppointmentExportRow(UUID id, LocalDate date, LocalTime startTime,
                                       LocalTime endTime, String doctorName,
                                       String patientName, String patientPhone,
                                       boolean patientOptedOut, String status, String source,
                                       Integer queuePosition, String notes,
                                       Instant createdAt) {
    }

    public enum AuditEventType {
        PATIENT_UPDATED, PATIENT_MERGED, PATIENT_OPT_OUT_CHANGED,
        CLINIC_PROFILE_UPDATED, EXPORT_PATIENTS, EXPORT_APPOINTMENTS
    }

    private static final String PATIENT_SELECT = """
            SELECT p.id, p.clinic_id, p.phone_e164, p.full_name, p.name_source,
                   p.notes, p.opted_out, p.opted_out_at, p.opt_out_source,
                   (SELECT COUNT(*) FROM t_appointment_master a
                     WHERE a.patient_id = p.id AND a.clinic_id = p.clinic_id)
                       AS appointment_count,
                   (SELECT MAX(w.slot_date) FROM t_appointment_master a
                      JOIN t_slot_windows w ON w.id = a.slot_window_id
                     WHERE a.patient_id = p.id AND a.clinic_id = p.clinic_id)
                       AS last_appointment_date,
                   p.created_at, p.updated_at
            FROM t_patient_master p
            """;

    private final JdbcClient jdbc;

    public PortalDirectoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- patients ----------

    /**
     * One page of the directory, name order (unnamed last). {@code namePattern}
     * / {@code phonePattern} are pre-escaped LIKE patterns or null for no
     * search; {@code optedOut} null means both.
     */
    public List<PatientRow> listPatients(UUID clinicId, String namePattern, String phonePattern,
                                         Boolean optedOut, int page, int size) {
        return jdbc.sql(PATIENT_SELECT + """
                        WHERE p.clinic_id = :c
                          AND (:namePattern IS NULL
                               OR LOWER(p.full_name) LIKE :namePattern ESCAPE '!'
                               OR p.phone_e164 LIKE :phonePattern ESCAPE '!')
                          AND (CAST(:optedOut AS BOOLEAN) IS NULL
                               OR p.opted_out = CAST(:optedOut AS BOOLEAN))
                        ORDER BY CASE WHEN p.full_name IS NULL THEN 1 ELSE 0 END,
                                 LOWER(p.full_name), p.phone_e164
                        LIMIT :limit OFFSET :offset
                        """)
                .param("c", clinicId)
                .param("namePattern", namePattern, Types.VARCHAR)
                .param("phonePattern", phonePattern, Types.VARCHAR)
                .param("optedOut", optedOut, Types.BOOLEAN)
                .param("limit", size)
                .param("offset", page * size)
                .query(PortalDirectoryRepository::mapPatient)
                .list();
    }

    public long countPatients(UUID clinicId, String namePattern, String phonePattern,
                              Boolean optedOut) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM t_patient_master p
                        WHERE p.clinic_id = :c
                          AND (:namePattern IS NULL
                               OR LOWER(p.full_name) LIKE :namePattern ESCAPE '!'
                               OR p.phone_e164 LIKE :phonePattern ESCAPE '!')
                          AND (CAST(:optedOut AS BOOLEAN) IS NULL
                               OR p.opted_out = CAST(:optedOut AS BOOLEAN))
                        """)
                .param("c", clinicId)
                .param("namePattern", namePattern, Types.VARCHAR)
                .param("phonePattern", phonePattern, Types.VARCHAR)
                .param("optedOut", optedOut, Types.BOOLEAN)
                .query(Long.class)
                .single();
    }

    /** One patient of the clinic; empty for another clinic's id. */
    public Optional<PatientRow> findPatient(UUID clinicId, UUID patientId) {
        return jdbc.sql(PATIENT_SELECT + "WHERE p.clinic_id = :c AND p.id = :id")
                .param("c", clinicId)
                .param("id", patientId)
                .query(PortalDirectoryRepository::mapPatient)
                .optional();
    }

    /**
     * Locks the patient row for a staff edit/merge inside the caller's
     * transaction, so two receptionists cannot interleave a patch and a
     * merge on the same patient. Empty for another clinic's id.
     */
    public Optional<PatientRow> lockPatient(UUID clinicId, UUID patientId) {
        return jdbc.sql("""
                        SELECT id FROM t_patient_master
                        WHERE clinic_id = :c AND id = :id FOR UPDATE
                        """)
                .param("c", clinicId)
                .param("id", patientId)
                .query(UUID.class)
                .optional()
                .flatMap(id -> findPatient(clinicId, id));
    }

    /** Appointment history, most recent first, bounded. */
    public List<HistoryRow> patientHistory(UUID clinicId, UUID patientId, int limit) {
        return jdbc.sql("""
                        SELECT a.id, a.doctor_id, d.name AS doctor_name, w.slot_date,
                               w.start_time, w.end_time, a.status, a.source,
                               a.queue_position, a.notes, a.created_at
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        JOIN t_doctor_master d ON d.id = a.doctor_id
                        WHERE a.clinic_id = :c AND a.patient_id = :p
                        ORDER BY w.slot_date DESC, w.start_time DESC, a.created_at DESC
                        LIMIT :limit
                        """)
                .param("c", clinicId)
                .param("p", patientId)
                .param("limit", limit)
                .query((rs, i) -> new HistoryRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("doctor_id", UUID.class),
                        rs.getString("doctor_name"),
                        rs.getObject("slot_date", LocalDate.class),
                        rs.getObject("start_time", LocalTime.class),
                        rs.getObject("end_time", LocalTime.class),
                        rs.getString("status"),
                        rs.getString("source"),
                        (Integer) rs.getObject("queue_position"),
                        rs.getString("notes"),
                        instant(rs, "created_at")))
                .list();
    }

    public long countUpcoming(UUID clinicId, UUID patientId, LocalDate fromDate) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        WHERE a.clinic_id = :c AND a.patient_id = :p
                          AND w.slot_date >= :from
                          AND a.status IN ('BOOKED_EXPECTED', 'CONFIRMED',
                                           'OVERFLOW_REVIEW', 'RESCHEDULE_REQUIRED')
                        """)
                .param("c", clinicId)
                .param("p", patientId)
                .param("from", fromDate)
                .query(Long.class)
                .single();
    }

    /**
     * Full replacement of the staff-editable patient fields, computed by
     * the service from the locked row. Clinic and phone never move here
     * (phone only canonicalises during a merge).
     */
    public void updatePatient(UUID clinicId, UUID patientId, String fullName, String nameSource,
                              String notes, boolean optedOut, Instant optedOutAt,
                              String optOutSource) {
        jdbc.sql("""
                        UPDATE t_patient_master
                        SET full_name = :n, name_source = :ns, notes = :notes,
                            opted_out = :oo, opted_out_at = :ooAt, opt_out_source = :ooSrc,
                            updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id
                        """)
                .param("n", fullName, Types.VARCHAR)
                .param("ns", nameSource, Types.VARCHAR)
                .param("notes", notes, Types.VARCHAR)
                .param("oo", optedOut)
                .param("ooAt", optedOutAt == null ? null : Timestamp.from(optedOutAt),
                        Types.TIMESTAMP)
                .param("ooSrc", optOutSource, Types.VARCHAR)
                .param("c", clinicId)
                .param("id", patientId)
                .update();
    }

    // ---------- duplicate merge ----------

    /** Moves every appointment of the duplicate onto the survivor. */
    public int reassignAppointments(UUID clinicId, UUID fromPatientId, UUID toPatientId) {
        return jdbc.sql("""
                        UPDATE t_appointment_master SET patient_id = :to, updated_at = NOW()
                        WHERE clinic_id = :c AND patient_id = :from
                        """)
                .param("to", toPatientId)
                .param("c", clinicId)
                .param("from", fromPatientId)
                .update();
    }

    /** Moves handoff episodes onto the survivor and the canonical phone. */
    public int reassignHandoffEpisodes(UUID clinicId, UUID fromPatientId, UUID toPatientId,
                                       String canonicalPhone) {
        return jdbc.sql("""
                        UPDATE t_handoff_episodes
                        SET patient_id = :to, patient_phone = :phone, updated_at = NOW()
                        WHERE clinic_id = :c AND patient_id = :from
                        """)
                .param("to", toPatientId)
                .param("phone", canonicalPhone)
                .param("c", clinicId)
                .param("from", fromPatientId)
                .update();
    }

    /**
     * Chat sessions are keyed by exact phone: a variant-phone session moves
     * to the canonical phone when no canonical session exists yet, otherwise
     * the canonical (live WhatsApp) session wins and the variant is dropped.
     */
    public void mergeChatSession(UUID clinicId, String variantPhone, String canonicalPhone) {
        if (variantPhone.equals(canonicalPhone)) {
            return;
        }
        int moved = jdbc.sql("""
                        UPDATE t_chat_sessions SET patient_phone = :canonical, updated_at = NOW()
                        WHERE clinic_id = :c AND patient_phone = :variant
                          AND NOT EXISTS (SELECT 1 FROM t_chat_sessions s
                                          WHERE s.clinic_id = :c
                                            AND s.patient_phone = :canonical)
                        """)
                .param("canonical", canonicalPhone)
                .param("c", clinicId)
                .param("variant", variantPhone)
                .update();
        if (moved == 0) {
            jdbc.sql("""
                            DELETE FROM t_chat_sessions
                            WHERE clinic_id = :c AND patient_phone = :variant
                            """)
                    .param("c", clinicId)
                    .param("variant", variantPhone)
                    .update();
        }
    }

    /** Deletes the merged-away duplicate row (after its references moved). */
    public void deletePatient(UUID clinicId, UUID patientId) {
        jdbc.sql("DELETE FROM t_patient_master WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId)
                .param("id", patientId)
                .update();
    }

    /** Survivor write after a merge, including the canonical phone. */
    public void updateMergedSurvivor(UUID clinicId, UUID patientId, String canonicalPhone,
                                     String fullName, String nameSource, String notes,
                                     boolean optedOut, Instant optedOutAt, String optOutSource) {
        jdbc.sql("""
                        UPDATE t_patient_master
                        SET phone_e164 = :phone, full_name = :n, name_source = :ns,
                            notes = :notes, opted_out = :oo, opted_out_at = :ooAt,
                            opt_out_source = :ooSrc, updated_at = NOW()
                        WHERE clinic_id = :c AND id = :id
                        """)
                .param("phone", canonicalPhone)
                .param("n", fullName, Types.VARCHAR)
                .param("ns", nameSource, Types.VARCHAR)
                .param("notes", notes, Types.VARCHAR)
                .param("oo", optedOut)
                .param("ooAt", optedOutAt == null ? null : Timestamp.from(optedOutAt),
                        Types.TIMESTAMP)
                .param("ooSrc", optOutSource, Types.VARCHAR)
                .param("c", clinicId)
                .param("id", patientId)
                .update();
    }

    // ---------- opt-out gate (STOP) ----------

    /**
     * True when any patient row for this phone (in any stored variant:
     * {@code +9198…}, {@code 9198…}, {@code 098…}, {@code 98…}) in the clinic
     * has opted out. This is the gate {@code OutboundMessenger} checks
     * before every patient-bound send, so a STOP recorded after a reminder
     * was queued still blocks the dispatch.
     */
    public boolean isOptedOut(UUID clinicId, String phoneE164) {
        List<String> variants = Phone.variants(phoneE164);
        return jdbc.sql("""
                        SELECT COUNT(*) FROM t_patient_master
                        WHERE clinic_id = :c AND opted_out = TRUE
                          AND phone_e164 IN (:v0, :v1, :v2, :v3)
                        """)
                .param("c", clinicId)
                .param("v0", variants.get(0))
                .param("v1", variants.get(1))
                .param("v2", variants.get(2))
                .param("v3", variants.get(3))
                .query(Long.class)
                .single() > 0;
    }

    /**
     * Sets or clears opt-out for every stored variant of the phone (STOP /
     * START from WhatsApp). Returns the affected patient ids so the caller
     * can audit. {@code optedOutAt} is stamped on opt-out and cleared on
     * opt-in.
     */
    public List<UUID> setOptedOutByPhone(UUID clinicId, String phoneE164, boolean optedOut,
                                         String source, Instant at) {
        List<String> variants = Phone.variants(phoneE164);
        List<UUID> ids = jdbc.sql("""
                        SELECT id FROM t_patient_master
                        WHERE clinic_id = :c AND phone_e164 IN (:v0, :v1, :v2, :v3)
                        """)
                .param("c", clinicId)
                .param("v0", variants.get(0))
                .param("v1", variants.get(1))
                .param("v2", variants.get(2))
                .param("v3", variants.get(3))
                .query(UUID.class)
                .list();
        if (!ids.isEmpty()) {
            jdbc.sql("""
                            UPDATE t_patient_master
                            SET opted_out = :oo,
                                opted_out_at = :ooAt,
                                opt_out_source = :src,
                                updated_at = NOW()
                            WHERE clinic_id = :c AND phone_e164 IN (:v0, :v1, :v2, :v3)
                            """)
                    .param("oo", optedOut)
                    .param("ooAt", optedOut && at != null ? Timestamp.from(at) : null,
                            Types.TIMESTAMP)
                    .param("src", optedOut ? source : null, Types.VARCHAR)
                    .param("c", clinicId)
                    .param("v0", variants.get(0))
                    .param("v1", variants.get(1))
                    .param("v2", variants.get(2))
                    .param("v3", variants.get(3))
                    .update();
        }
        return ids;
    }

    // ---------- clinic profile ----------

    /** The active clinic's profile; empty for an unknown/deactivated clinic. */
    public Optional<ClinicProfileRow> findClinicProfile(UUID clinicId) {
        return jdbc.sql("""
                        SELECT id, name, timezone, wa_display_phone, slot_duration_mins,
                               address, city, contact_phone, contact_email,
                               consultation_fee_paise, services_json, faq_json,
                               profile_version, profile_updated_at
                        FROM t_clinic_master
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("c", clinicId)
                .query((rs, i) -> new ClinicProfileRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getString("timezone"),
                        rs.getString("wa_display_phone"),
                        rs.getInt("slot_duration_mins"),
                        rs.getString("address"),
                        rs.getString("city"),
                        rs.getString("contact_phone"),
                        rs.getString("contact_email"),
                        (Long) rs.getObject("consultation_fee_paise"),
                        rs.getString("services_json"),
                        rs.getString("faq_json"),
                        rs.getLong("profile_version"),
                        instant(rs, "profile_updated_at")))
                .optional();
    }

    /**
     * Full replacement of the editable profile fields and a
     * {@code profile_version} bump, in one statement. The service only
     * calls this when a value actually changed, so the version (and the
     * ETag derived from it) moves exactly when the AI/portal context does.
     */
    public void updateClinicProfile(UUID clinicId, String name, String timezone,
                                    int slotDurationMins, String address, String city,
                                    String contactPhone, String contactEmail,
                                    Long consultationFeePaise, String servicesJson,
                                    String faqJson) {
        jdbc.sql("""
                        UPDATE t_clinic_master
                        SET name = :name, timezone = :tz, slot_duration_mins = :slot,
                            address = :address, city = :city,
                            contact_phone = :contactPhone, contact_email = :contactEmail,
                            consultation_fee_paise = :fee,
                            services_json = :services, faq_json = :faq,
                            profile_version = profile_version + 1,
                            profile_updated_at = NOW(), updated_at = NOW()
                        WHERE id = :c AND is_active = TRUE
                        """)
                .param("name", name)
                .param("tz", timezone)
                .param("slot", slotDurationMins)
                .param("address", address, Types.VARCHAR)
                .param("city", city, Types.VARCHAR)
                .param("contactPhone", contactPhone, Types.VARCHAR)
                .param("contactEmail", contactEmail, Types.VARCHAR)
                .param("fee", consultationFeePaise, Types.BIGINT)
                .param("services", servicesJson)
                .param("faq", faqJson)
                .param("c", clinicId)
                .update();
    }

    // ---------- CSV export ----------

    /** Patients for export (same filters as the directory), bounded. */
    public List<PatientRow> exportPatients(UUID clinicId, String namePattern, String phonePattern,
                                           Boolean optedOut, int limit) {
        return listPatients(clinicId, namePattern, phonePattern, optedOut, 0, limit);
    }

    /** Appointments in a clinic-local date range for export, bounded. */
    public List<AppointmentExportRow> exportAppointments(UUID clinicId, LocalDate from,
                                                         LocalDate to, int limit) {
        return jdbc.sql("""
                        SELECT a.id, w.slot_date, w.start_time, w.end_time,
                               d.name AS doctor_name, p.full_name AS patient_name,
                               p.phone_e164 AS patient_phone, p.opted_out AS patient_opted_out,
                               a.status, a.source, a.queue_position, a.notes, a.created_at
                        FROM t_appointment_master a
                        JOIN t_slot_windows w ON w.id = a.slot_window_id
                        JOIN t_doctor_master d ON d.id = a.doctor_id
                        JOIN t_patient_master p ON p.id = a.patient_id
                        WHERE a.clinic_id = :c AND w.slot_date >= :from AND w.slot_date <= :to
                        ORDER BY w.slot_date, w.start_time, a.queue_position, a.created_at
                        LIMIT :limit
                        """)
                .param("c", clinicId)
                .param("from", from)
                .param("to", to)
                .param("limit", limit)
                .query((rs, i) -> new AppointmentExportRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("slot_date", LocalDate.class),
                        rs.getObject("start_time", LocalTime.class),
                        rs.getObject("end_time", LocalTime.class),
                        rs.getString("doctor_name"),
                        rs.getString("patient_name"),
                        rs.getString("patient_phone"),
                        rs.getBoolean("patient_opted_out"),
                        rs.getString("status"),
                        rs.getString("source"),
                        (Integer) rs.getObject("queue_position"),
                        rs.getString("notes"),
                        instant(rs, "created_at")))
                .list();
    }

    // ---------- audit ----------

    /**
     * Records one directory/profile/export action in the same transaction
     * as the action itself. {@code detail} carries field names / counts
     * only — never patient names, phone numbers or note text.
     * {@code actorUserId} is null for patient-initiated STOP/START.
     */
    public void recordAudit(UUID clinicId, UUID actorUserId, String actorName, String actorRole,
                            AuditEventType eventType, UUID entityId, String detail) {
        jdbc.sql("""
                        INSERT INTO t_portal_directory_audit_event
                            (id, clinic_id, actor_user_id, actor_name, actor_role,
                             event_type, entity_id, detail)
                        VALUES (:id, :c, :actor, :actorName, :role, :type, :entity, :detail)
                        """)
                .param("id", UUID.randomUUID())
                .param("c", clinicId)
                .param("actor", actorUserId, Types.OTHER)
                .param("actorName", actorName, Types.VARCHAR)
                .param("role", actorRole)
                .param("type", eventType.name())
                .param("entity", entityId, Types.OTHER)
                .param("detail", detail, Types.VARCHAR)
                .update();
    }

    private static PatientRow mapPatient(ResultSet rs, int rowNum) throws SQLException {
        return new PatientRow(
                rs.getObject("id", UUID.class),
                rs.getObject("clinic_id", UUID.class),
                rs.getString("phone_e164"),
                rs.getString("full_name"),
                rs.getString("name_source"),
                rs.getString("notes"),
                rs.getBoolean("opted_out"),
                instant(rs, "opted_out_at"),
                rs.getString("opt_out_source"),
                rs.getLong("appointment_count"),
                rs.getObject("last_appointment_date", LocalDate.class),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}
