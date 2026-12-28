package com.shivam.doctordesk.portal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository;
import com.shivam.doctordesk.portal.PortalDirectoryService.ClinicContextView;
import com.shivam.doctordesk.portal.PortalDirectoryService.ClinicProfilePatch;
import com.shivam.doctordesk.portal.PortalDirectoryService.CsvExport;
import com.shivam.doctordesk.portal.PortalDirectoryService.FaqEntry;
import com.shivam.doctordesk.portal.PortalDirectoryService.MergeView;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientDetail;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientPage;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientPatch;
import com.shivam.doctordesk.support.TestJson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Issue #38 against H2 (PostgreSQL mode) with DDL mirroring migrations
 * V2/V10/V12/V14/V15/V19: patient directory search/detail/history, staff
 * edits with STAFF_ENTERED provenance, duplicate merge rules, clinic
 * profile + FAQ versioning for the AI context, opt-out visibility/gate
 * data, and DPDP-audited CSV export. Tenant isolation throughout:
 * another clinic's patient is 404 and never appears in lists/exports.
 */
class PortalDirectoryServiceTests {

    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID OTHER_CLINIC_ID = UUID.randomUUID();
    private static final UUID DOCTOR_ID = UUID.randomUUID();
    private static final Instant T0 = Instant.parse("2026-12-28T04:30:00Z"); // 10:00 IST

    private JdbcClient jdbc;
    private PortalDirectoryRepository directory;
    private PortalDirectoryService service;
    private TransactionTemplate tx;

    private final ClinicPrincipal admin = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
            ClinicRole.ADMIN, null, "Clinic Admin", "admin@test.example");
    private final ClinicPrincipal reception = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
            ClinicRole.RECEPTION, null, "Riya Reception", "riya@test.example");
    private final ClinicPrincipal doctor = new ClinicPrincipal(UUID.randomUUID(), CLINIC_ID,
            ClinicRole.DOCTOR, DOCTOR_ID, "Dr A", null);
    private final ClinicPrincipal otherClinic = new ClinicPrincipal(UUID.randomUUID(),
            OTHER_CLINIC_ID, ClinicRole.ADMIN, null, "Other Admin", null);

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:portal-directory-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = JdbcClient.create(dataSource);
        createSchema();
        seedClinic(CLINIC_ID, "Test Clinic", "pnid-1");
        seedClinic(OTHER_CLINIC_ID, "Other Clinic", "pnid-2");
        seedUser(admin);
        seedUser(reception);
        seedUser(doctor);
        seedUser(otherClinic);
        jdbc.sql("INSERT INTO t_doctor_master (id, clinic_id, name, specialization) "
                        + "VALUES (:id, :c, 'Dr A', 'General')")
                .param("id", DOCTOR_ID).param("c", CLINIC_ID).update();
        directory = new PortalDirectoryRepository(jdbc);
        service = new PortalDirectoryService(directory, TestJson.support(),
                Clock.fixed(T0, ZoneId.of("UTC")));
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    private void createSchema() {
        jdbc.sql("""
                CREATE TABLE t_clinic_master (
                    id UUID PRIMARY KEY, name VARCHAR(150) NOT NULL,
                    wa_phone_number_id VARCHAR(64) NOT NULL UNIQUE,
                    wa_display_phone VARCHAR(20) NOT NULL,
                    timezone VARCHAR(50) NOT NULL DEFAULT 'Asia/Kolkata',
                    slot_duration_mins INT NOT NULL DEFAULT 15,
                    is_active BOOLEAN NOT NULL DEFAULT TRUE,
                    address VARCHAR(500), city VARCHAR(100),
                    contact_phone VARCHAR(20), contact_email VARCHAR(254),
                    consultation_fee_paise BIGINT,
                    services_json TEXT NOT NULL DEFAULT '[]',
                    faq_json TEXT NOT NULL DEFAULT '[]',
                    profile_version BIGINT NOT NULL DEFAULT 1,
                    profile_updated_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_clinic_user (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, name VARCHAR(150) NOT NULL)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_doctor_master (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, name VARCHAR(150) NOT NULL,
                    specialization VARCHAR(100))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_patient_master (
                    id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, clinic_id UUID NOT NULL,
                    phone_e164 VARCHAR(20) NOT NULL, full_name VARCHAR(150),
                    name_source VARCHAR(30), notes TEXT,
                    opted_out BOOLEAN NOT NULL DEFAULT FALSE,
                    opted_out_at TIMESTAMP WITH TIME ZONE, opt_out_source VARCHAR(20),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT uq_patient_clinic_phone UNIQUE (clinic_id, phone_e164))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_slot_windows (
                    id UUID PRIMARY KEY, clinic_id UUID NOT NULL, doctor_id UUID NOT NULL,
                    slot_date DATE NOT NULL, window_code VARCHAR(30) NOT NULL,
                    start_time TIME NOT NULL, end_time TIME NOT NULL)
                """).update();
        jdbc.sql("""
                CREATE TABLE t_appointment_master (
                    id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, clinic_id UUID NOT NULL,
                    doctor_id UUID NOT NULL, patient_id UUID NOT NULL,
                    slot_window_id UUID NOT NULL, queue_position INT,
                    status VARCHAR(30) NOT NULL DEFAULT 'BOOKED_EXPECTED',
                    source VARCHAR(20) NOT NULL DEFAULT 'WHATSAPP', notes TEXT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_handoff_episodes (
                    id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, clinic_id UUID NOT NULL,
                    patient_id UUID NOT NULL, patient_phone VARCHAR(20) NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
        jdbc.sql("""
                CREATE TABLE t_chat_sessions (
                    id UUID DEFAULT RANDOM_UUID() PRIMARY KEY, clinic_id UUID NOT NULL,
                    patient_phone VARCHAR(20) NOT NULL, state VARCHAR(30) NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
                    CONSTRAINT uq_chat_session UNIQUE (clinic_id, patient_phone))
                """).update();
        jdbc.sql("""
                CREATE TABLE t_portal_directory_audit_event (
                    id UUID PRIMARY KEY, seq BIGINT GENERATED ALWAYS AS IDENTITY,
                    clinic_id UUID NOT NULL, actor_user_id UUID, actor_name VARCHAR(150),
                    actor_role VARCHAR(20) NOT NULL, event_type VARCHAR(40) NOT NULL,
                    entity_id UUID, detail VARCHAR(300),
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW())
                """).update();
    }

    private void seedClinic(UUID id, String name, String pnid) {
        jdbc.sql("INSERT INTO t_clinic_master (id, name, wa_phone_number_id, wa_display_phone) "
                        + "VALUES (:id, :n, :pnid, '+918000000000')")
                .param("id", id).param("n", name).param("pnid", pnid).update();
    }

    private void seedUser(ClinicPrincipal principal) {
        jdbc.sql("INSERT INTO t_clinic_user (id, clinic_id, name) VALUES (:id, :c, :n)")
                .param("id", principal.userId()).param("c", principal.clinicId())
                .param("n", principal.name()).update();
    }

    private UUID seedPatient(UUID clinicId, String phone, String name, String nameSource) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_patient_master (id, clinic_id, phone_e164, full_name, name_source) "
                        + "VALUES (:id, :c, :p, :n, :ns)")
                .param("id", id).param("c", clinicId).param("p", phone)
                .param("n", name).param("ns", nameSource).update();
        return id;
    }

    private UUID seedAppointment(UUID clinicId, UUID patientId, LocalDate date, String status) {
        UUID windowId = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_slot_windows (id, clinic_id, doctor_id, slot_date, window_code, "
                        + "start_time, end_time) VALUES (:id, :c, :d, :date, 'MORNING', "
                        + "TIME '10:00', TIME '11:00')")
                .param("id", windowId).param("c", clinicId).param("d", DOCTOR_ID)
                .param("date", date).update();
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO t_appointment_master (id, clinic_id, doctor_id, patient_id, "
                        + "slot_window_id, queue_position, status) "
                        + "VALUES (:id, :c, :d, :p, :w, 1, :s)")
                .param("id", id).param("c", clinicId).param("d", DOCTOR_ID)
                .param("p", patientId).param("w", windowId).param("s", status).update();
        return id;
    }

    private List<String> auditEvents() {
        return jdbc.sql("SELECT event_type || ' ' || COALESCE(detail, '') "
                        + "FROM t_portal_directory_audit_event ORDER BY seq")
                .query(String.class).list();
    }

    // ---------- directory search / detail ----------

    @Test
    void searchByNameAndPhoneDigitsPaginatedAndTenantScoped() {
        UUID asha = seedPatient(CLINIC_ID, "+919883146865", "Asha Rao", "PATIENT_CONFIRMED");
        seedPatient(CLINIC_ID, "+919800000002", "Bala Kumar", "WHATSAPP_PROFILE");
        seedPatient(CLINIC_ID, "+919800000003", null, null);
        seedPatient(OTHER_CLINIC_ID, "+919883146865", "Asha Other", "PATIENT_CONFIRMED");
        seedAppointment(CLINIC_ID, asha, LocalDate.of(2026, 12, 20), "COMPLETED");

        PatientPage byName = service.listPatients(reception, "asha", null, 0, 20);
        assertThat(byName.totalElements()).isEqualTo(1);
        assertThat(byName.content().get(0).id()).isEqualTo(asha);
        assertThat(byName.content().get(0).nameSource()).isEqualTo("PATIENT_CONFIRMED");
        assertThat(byName.content().get(0).appointmentCount()).isEqualTo(1);
        assertThat(byName.content().get(0).lastAppointmentDate())
                .isEqualTo(LocalDate.of(2026, 12, 20));

        PatientPage byPhone = service.listPatients(reception, "98831", null, 0, 20);
        assertThat(byPhone.content()).extracting(p -> p.id()).containsExactly(asha);

        PatientPage firstPage = service.listPatients(reception, null, null, 0, 2);
        assertThat(firstPage.totalElements()).isEqualTo(3);
        assertThat(firstPage.totalPages()).isEqualTo(2);
        assertThat(firstPage.content()).hasSize(2);
        assertThat(service.listPatients(reception, null, null, 1, 2).content()).hasSize(1);

        assertThatThrownBy(() -> service.listPatients(doctor, null, null, 0, 20))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThatThrownBy(() -> service.listPatients(reception, null, null, -1, 20))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> service.listPatients(reception, null, null, 0, 101))
                .isInstanceOf(PortalException.class);
    }

    @Test
    void detailShowsHistoryNameSourceAndOptOut() {
        UUID patient = seedPatient(CLINIC_ID, "+919883146865", "Asha Rao", "WHATSAPP_PROFILE");
        seedAppointment(CLINIC_ID, patient, LocalDate.of(2026, 12, 20), "COMPLETED");
        seedAppointment(CLINIC_ID, patient, LocalDate.of(2026, 12, 30), "BOOKED_EXPECTED");
        jdbc.sql("UPDATE t_patient_master SET opted_out = TRUE, opted_out_at = :at, "
                        + "opt_out_source = 'STOP' WHERE id = :id")
                .param("at", Timestamp.from(T0)).param("id", patient).update();

        PatientDetail detail = service.getPatient(reception, patient, 50);
        assertThat(detail.nameSource()).isEqualTo("WHATSAPP_PROFILE");
        assertThat(detail.optedOut()).isTrue();
        assertThat(detail.optOutSource()).isEqualTo("STOP");
        assertThat(detail.optedOutAt()).isEqualTo(T0);
        assertThat(detail.appointmentCount()).isEqualTo(2);
        assertThat(detail.upcomingCount()).isEqualTo(1);
        assertThat(detail.appointments()).hasSize(2);
        assertThat(detail.appointments().get(0).date()).isEqualTo(LocalDate.of(2026, 12, 30));
        assertThat(detail.appointments().get(0).doctorName()).isEqualTo("Dr A");
        assertThat(detail.appointments().get(0).startTime()).isEqualTo("10:00");

        UUID otherPatient = seedPatient(OTHER_CLINIC_ID, "+919800000009", "Other", null);
        assertThatThrownBy(() -> service.getPatient(reception, otherPatient, 50))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void optedOutFilterListsOnlyOptedOutPatients() {
        UUID in = seedPatient(CLINIC_ID, "+919800000001", "In Patient", null);
        UUID out = seedPatient(CLINIC_ID, "+919800000002", "Out Patient", null);
        jdbc.sql("UPDATE t_patient_master SET opted_out = TRUE WHERE id = :id")
                .param("id", out).update();

        assertThat(service.listPatients(reception, null, true, 0, 20).content())
                .extracting(p -> p.id()).containsExactly(out);
        assertThat(service.listPatients(reception, null, false, 0, 20).content())
                .extracting(p -> p.id()).containsExactly(in);
    }

    // ---------- staff edits ----------

    @Test
    void patchNameIsStaffEnteredNotesAndOptOutAudited() {
        UUID patient = seedPatient(CLINIC_ID, "+919883146865", "Asha R", "WHATSAPP_PROFILE");

        PatientDetail patched = tx.execute(status -> service.patchPatient(reception, patient,
                new PatientPatch("Asha Rao", "Prefers morning slots", null)));
        assertThat(patched.name()).isEqualTo("Asha Rao");
        assertThat(patched.nameSource()).isEqualTo("STAFF_ENTERED");
        assertThat(patched.notes()).isEqualTo("Prefers morning slots");

        PatientDetail optedOut = tx.execute(status -> service.patchPatient(reception, patient,
                new PatientPatch(null, null, true)));
        assertThat(optedOut.optedOut()).isTrue();
        assertThat(optedOut.optOutSource()).isEqualTo("PORTAL");
        assertThat(optedOut.optedOutAt()).isEqualTo(T0);
        assertThat(directory.isOptedOut(CLINIC_ID, "9883146865")).isTrue();

        PatientDetail backIn = tx.execute(status -> service.patchPatient(admin, patient,
                new PatientPatch(null, "", false)));
        assertThat(backIn.optedOut()).isFalse();
        assertThat(backIn.optedOutAt()).isNull();
        assertThat(backIn.notes()).isNull();

        assertThat(auditEvents()).containsExactly(
                "PATIENT_UPDATED fields=name,notes",
                "PATIENT_OPT_OUT_CHANGED fields=optedOut optedOut=true",
                "PATIENT_UPDATED fields=notes,optedOut optedOut=false");
        // Audit detail never carries PII.
        assertThat(String.join(" ", auditEvents())).doesNotContain("Asha", "98831");

        assertThatThrownBy(() -> tx.execute(status -> service.patchPatient(reception, patient,
                new PatientPatch(null, null, null))))
                .isInstanceOf(PortalException.class);
        UUID otherPatient = seedPatient(OTHER_CLINIC_ID, "+919800000009", "Other", null);
        assertThatThrownBy(() -> tx.execute(status -> service.patchPatient(reception,
                otherPatient, new PatientPatch("Hacked", null, null))))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---------- merge ----------

    @Test
    void mergePhoneVariantsMovesHistoryAndOptOutWins() {
        UUID survivor = seedPatient(CLINIC_ID, "9883146865", "Asha R", "WHATSAPP_PROFILE");
        UUID duplicate = seedPatient(CLINIC_ID, "+919883146865", "Asha Rao", "PATIENT_CONFIRMED");
        seedAppointment(CLINIC_ID, survivor, LocalDate.of(2026, 12, 20), "COMPLETED");
        seedAppointment(CLINIC_ID, duplicate, LocalDate.of(2026, 12, 30), "BOOKED_EXPECTED");
        jdbc.sql("UPDATE t_patient_master SET notes = 'Survivor note' WHERE id = :id")
                .param("id", survivor).update();
        jdbc.sql("UPDATE t_patient_master SET notes = 'Duplicate note', opted_out = TRUE, "
                        + "opted_out_at = :at, opt_out_source = 'STOP' WHERE id = :id")
                .param("at", Timestamp.from(T0)).param("id", duplicate).update();
        jdbc.sql("INSERT INTO t_handoff_episodes (clinic_id, patient_id, patient_phone) "
                        + "VALUES (:c, :p, '+919883146865')")
                .param("c", CLINIC_ID).param("p", duplicate).update();
        jdbc.sql("INSERT INTO t_chat_sessions (clinic_id, patient_phone, state) "
                        + "VALUES (:c, '9883146865', 'IDLE')")
                .param("c", CLINIC_ID).update();

        MergeView merged = tx.execute(status -> service.mergePatient(reception, survivor,
                duplicate));

        assertThat(merged.mergedPatientId()).isEqualTo(duplicate);
        assertThat(merged.appointmentsMoved()).isEqualTo(1);
        assertThat(merged.handoffEpisodesMoved()).isEqualTo(1);
        assertThat(merged.patient().phone()).isEqualTo("+919883146865");
        assertThat(merged.patient().name()).isEqualTo("Asha Rao");
        assertThat(merged.patient().nameSource()).isEqualTo("PATIENT_CONFIRMED");
        assertThat(merged.patient().optedOut()).isTrue();
        assertThat(merged.patient().optOutSource()).isEqualTo("STOP");
        assertThat(merged.patient().appointmentCount()).isEqualTo(2);

        PatientDetail detail = service.getPatient(reception, survivor, 50);
        assertThat(detail.notes()).isEqualTo("Survivor note\nDuplicate note");
        assertThat(detail.appointments()).hasSize(2);
        assertThatThrownBy(() -> service.getPatient(reception, duplicate, 50))
                .isInstanceOf(PortalException.class);
        assertThat(jdbc.sql("SELECT patient_phone FROM t_chat_sessions WHERE clinic_id = :c")
                .param("c", CLINIC_ID).query(String.class).single())
                .isEqualTo("+919883146865");
        assertThat(auditEvents()).anyMatch(e -> e.startsWith("PATIENT_MERGED"));
    }

    @Test
    void mergeRejectsNonDuplicatesSelfAndOtherClinic() {
        UUID a = seedPatient(CLINIC_ID, "+919800000001", "A", null);
        UUID b = seedPatient(CLINIC_ID, "+919800000002", "B", null);
        UUID other = seedPatient(OTHER_CLINIC_ID, "9800000001", "Other A", null);

        assertThatThrownBy(() -> tx.execute(status -> service.mergePatient(reception, a, b)))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThatThrownBy(() -> tx.execute(status -> service.mergePatient(reception, a, a)))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThatThrownBy(() -> tx.execute(status -> service.mergePatient(reception, a, other)))
                .isInstanceOf(PortalException.class)
                .extracting(e -> ((PortalException) e).status())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // Nothing moved or deleted.
        assertThat(service.listPatients(reception, null, null, 0, 20).totalElements())
                .isEqualTo(2);
    }

    // ---------- clinic profile / FAQ versioning ----------

    @Test
    void clinicProfilePatchBumpsVersionOnlyOnChangeAndFeedsContext() {
        var initial = service.getClinic(reception);
        assertThat(initial.profileVersion()).isEqualTo(1);
        assertThat(initial.faq()).isEmpty();

        ClinicProfilePatch patch = new ClinicProfilePatch(null, "City Care Clinic", null,
                "12 MG Road", "Pune", "Asia/Kolkata", "9883146865", "Care@CityCare.example",
                50000L, List.of("General consult", "Vaccination", "General consult"),
                List.of(new FaqEntry("What is the consultation fee?", "Rs 500."),
                        new FaqEntry("Where are you?", "12 MG Road, Pune.")));
        var updated = tx.execute(status -> service.patchClinic(admin, patch));
        assertThat(updated.name()).isEqualTo("City Care Clinic");
        assertThat(updated.displayName()).isEqualTo("City Care Clinic");
        assertThat(updated.address()).isEqualTo("12 MG Road");
        assertThat(updated.city()).isEqualTo("Pune");
        assertThat(updated.contactPhone()).isEqualTo("+919883146865");
        assertThat(updated.contactEmail()).isEqualTo("care@citycare.example");
        assertThat(updated.consultationFeePaise()).isEqualTo(50000L);
        assertThat(updated.services()).containsExactly("General consult", "Vaccination");
        assertThat(updated.faq()).hasSize(2);
        assertThat(updated.profileVersion()).isEqualTo(2);
        assertThat(updated.profileUpdatedAt()).isNotNull();

        // Same patch again: no change, no version bump, no extra audit.
        var again = tx.execute(status -> service.patchClinic(admin, patch));
        assertThat(again.profileVersion()).isEqualTo(2);
        assertThat(auditEvents()).filteredOn(e -> e.startsWith("CLINIC_PROFILE_UPDATED"))
                .hasSize(1);

        // FAQ-only edit bumps the version the AI service polls by ETag.
        var faqEdit = tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch(null, null, null, null, null, null, null, null, null,
                        null, List.of(new FaqEntry("Timings?", "10 AM - 8 PM.")))));
        assertThat(faqEdit.profileVersion()).isEqualTo(3);
        assertThat(PortalDirectoryService.profileEtag(faqEdit.profileVersion()))
                .isEqualTo("\"clinic-profile-v3\"");

        ClinicContextView context = service.getClinicContext(doctor);
        assertThat(context.profileVersion()).isEqualTo(3);
        assertThat(context.faq()).containsExactly(new FaqEntry("Timings?", "10 AM - 8 PM."));
        assertThat(context.consultationFeePaise()).isEqualTo(50000L);
        assertThat(context.city()).isEqualTo("Pune");

        // Clearing fields works; slot duration still editable (#35 contract).
        var cleared = tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch(null, null, 10, "", "", null, "", "", null,
                        List.of(), List.of())));
        assertThat(cleared.address()).isNull();
        assertThat(cleared.slotDurationMins()).isEqualTo(10);
        assertThat(cleared.services()).isEmpty();
        assertThat(cleared.faq()).isEmpty();
        assertThat(cleared.profileVersion()).isEqualTo(4);
    }

    @Test
    void clinicProfilePatchValidatesAndIsAdminOnly() {
        ClinicProfilePatch empty = new ClinicProfilePatch(null, null, null, null, null, null,
                null, null, null, null, null);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(admin, empty)))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(reception,
                new ClinicProfilePatch("New Name", null, null, null, null, null, null, null,
                        null, null, null))))
                .isInstanceOf(AuthException.class)
                .extracting(e -> ((AuthException) e).status())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch(null, null, null, null, null, "Not/AZone", null, null,
                        null, null, null))))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch(null, null, null, null, null, null, null,
                        "not-an-email", null, null, null))))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch(null, null, null, null, null, null, null, null, -1L,
                        null, null))))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch("Name A", "Name B", null, null, null, null, null, null,
                        null, null, null))))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.patchClinic(admin,
                new ClinicProfilePatch(null, null, null, null, null, null, null, null, null,
                        null, List.of(new FaqEntry("", "answer"))))))
                .isInstanceOf(PortalException.class);
        assertThat(service.getClinic(admin).profileVersion()).isEqualTo(1);
    }

    // ---------- export ----------

    @Test
    void exportsAreAdminOnlyAuditedAndCsvSafe() {
        UUID asha = seedPatient(CLINIC_ID, "+919883146865", "Asha, Rao", "PATIENT_CONFIRMED");
        seedPatient(CLINIC_ID, "+919800000002", "=SUM(A1:A2)", null);
        seedPatient(OTHER_CLINIC_ID, "+919800000003", "Other Patient", null);
        seedAppointment(CLINIC_ID, asha, LocalDate.of(2026, 12, 28), "BOOKED_EXPECTED");
        seedAppointment(CLINIC_ID, asha, LocalDate.of(2025, 1, 1), "COMPLETED");

        CsvExport patients = tx.execute(status -> service.exportPatients(admin, null, null));
        assertThat(patients.rows()).isEqualTo(2);
        assertThat(patients.truncated()).isFalse();
        assertThat(patients.filename()).isEqualTo("patients-2026-12-28.csv");
        assertThat(patients.content()).contains("patient_id,name,phone");
        assertThat(patients.content()).contains("\"Asha, Rao\"");
        assertThat(patients.content()).contains("'=SUM(A1:A2)");
        assertThat(patients.content()).doesNotContain("Other Patient");

        CsvExport appointments = tx.execute(status -> service.exportAppointments(admin,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31)));
        assertThat(appointments.rows()).isEqualTo(1);
        assertThat(appointments.content()).contains("appointment_id,date,start_time");
        assertThat(appointments.content()).contains("2026-12-28,10:00,11:00,Dr A");

        assertThat(auditEvents()).contains(
                "EXPORT_PATIENTS rows=2 truncated=false optedOut=null search=false",
                "EXPORT_APPOINTMENTS rows=1 truncated=false from=2026-12-01 to=2026-12-31");

        assertThatThrownBy(() -> tx.execute(status -> service.exportPatients(reception,
                null, null)))
                .isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.exportAppointments(admin,
                LocalDate.of(2026, 12, 31), LocalDate.of(2026, 12, 1))))
                .isInstanceOf(PortalException.class);
        assertThatThrownBy(() -> tx.execute(status -> service.exportAppointments(admin,
                LocalDate.of(2024, 1, 1), LocalDate.of(2026, 12, 31))))
                .isInstanceOf(PortalException.class);
    }

    // ---------- opt-out gate data / phone canonicalisation ----------

    @Test
    void stopOptOutMatchesEveryPhoneVariant() {
        UUID patient = seedPatient(CLINIC_ID, "+919883146865", "Asha Rao", null);
        assertThat(directory.isOptedOut(CLINIC_ID, "+919883146865")).isFalse();

        List<UUID> affected = tx.execute(status -> directory.setOptedOutByPhone(
                CLINIC_ID, "9883146865", true, "STOP", T0));
        assertThat(affected).containsExactly(patient);
        assertThat(directory.isOptedOut(CLINIC_ID, "+919883146865")).isTrue();
        assertThat(directory.isOptedOut(CLINIC_ID, "09883146865")).isTrue();
        assertThat(directory.isOptedOut(OTHER_CLINIC_ID, "+919883146865")).isFalse();

        tx.execute(status -> directory.setOptedOutByPhone(
                CLINIC_ID, "+919883146865", false, "STOP", T0));
        assertThat(directory.isOptedOut(CLINIC_ID, "9883146865")).isFalse();
        assertThat(service.getPatient(reception, patient, 10).optOutSource()).isNull();
    }

    @Test
    void phoneCanonicalisationUnifiesIndianVariants() {
        assertThat(Phone.canonical("9883146865")).isEqualTo("+919883146865");
        assertThat(Phone.canonical("09883146865")).isEqualTo("+919883146865");
        assertThat(Phone.canonical("919883146865")).isEqualTo("+919883146865");
        assertThat(Phone.canonical("+91 98831 46865")).isEqualTo("+919883146865");
        assertThat(Phone.variants("+919883146865"))
                .containsExactly("+919883146865", "919883146865", "09883146865", "9883146865");
        assertThat(LocalTime.of(10, 0).toString()).isEqualTo("10:00");
    }
}
