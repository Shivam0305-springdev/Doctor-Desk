package com.shivam.doctordesk.portal;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.type.TypeReference;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.common.Phone;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.AppointmentExportRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.AuditEventType;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.ClinicProfileRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.HistoryRow;
import com.shivam.doctordesk.infrastructure.persistence.PortalDirectoryRepository.PatientRow;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicView;

/**
 * Clinic-portal patient directory and clinic settings (issue #38):
 * reception finds any patient in seconds, sees booking history and
 * opt-out status, fixes names/notes, merges duplicate phone-variant
 * rows, and edits the clinic profile (name, address, city, timezone,
 * contact, consultation fee, services, FAQ) that feeds patient-facing
 * answers and the AI service context (#27) without a deploy.
 *
 * <p>Tenant and role rules come from the JWT principal (issue #33) and
 * are re-checked here, not only in the controllers: the clinic is always
 * {@link ClinicPrincipal#clinicId()}, another clinic's patient id answers
 * 404, the directory is ADMIN/RECEPTION, clinic-profile edits and CSV
 * exports are ADMIN-only (DPDP: bulk patient data leaves only through an
 * audited admin export), and every mutation/export writes a PII-free
 * audit row in the same transaction (migration V19).
 *
 * <p><b>Duplicate merge rules.</b> Two rows are duplicates only when they
 * are in the same clinic and their phones canonicalise to the same E.164
 * number ({@code 98…} / {@code 098…} / {@code 9198…} / {@code +9198…});
 * anything else is 409. The path patient survives: appointments and
 * handoff episodes move onto it, the variant chat session moves to the
 * canonical phone (or is dropped when a canonical session already
 * exists), then the duplicate row is deleted and the survivor's phone
 * canonicalises. Name provenance wins by rank
 * PATIENT_CONFIRMED &gt; STAFF_ENTERED &gt; WHATSAPP_PROFILE (ties keep
 * the survivor), notes concatenate when both sides have distinct text,
 * and opt-out is OR-ed — a STOP on either row keeps the merged patient
 * opted out, with the earliest opt-out instant.
 *
 * <p><b>Profile versioning.</b> Every actual profile change bumps
 * {@code profileVersion} exactly once; a patch that changes nothing
 * bumps nothing and audits nothing. The version is the ETag for
 * {@code GET /api/clinic} and {@code GET /api/clinic/context}, so the AI
 * service can poll with {@code If-None-Match} and refetch its context
 * only when the clinic edited something.
 */
@Service
public class PortalDirectoryService {

    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_HISTORY_LIMIT = 200;
    static final int MAX_EXPORT_ROWS = 50_000;
    static final int MAX_EXPORT_RANGE_DAYS = 366;
    static final int MAX_SERVICES = 50;
    static final int MAX_FAQ_ENTRIES = 50;

    private static final DateTimeFormatter CSV_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    // ---------- API views ----------

    /** One FAQ entry shown to patients / fed to the AI service context. */
    public record FaqEntry(String question, String answer) {
    }

    /** Directory list row: identity, opt-out state, visit aggregates. */
    public record PatientSummary(UUID id, String name, String phone, String nameSource,
                                 boolean optedOut, Instant optedOutAt, String optOutSource,
                                 long appointmentCount, LocalDate lastAppointmentDate,
                                 Instant createdAt, Instant updatedAt) {

        static PatientSummary from(PatientRow row) {
            return new PatientSummary(row.id(), row.fullName(), row.phoneE164(),
                    row.nameSource(), row.optedOut(), row.optedOutAt(), row.optOutSource(),
                    row.appointmentCount(), row.lastAppointmentDate(),
                    row.createdAt(), row.updatedAt());
        }
    }

    public record PatientPage(List<PatientSummary> content, int page, int size,
                              long totalElements, int totalPages) {
    }

    /** One appointment in the patient history. */
    public record HistoryItem(UUID id, UUID doctorId, String doctorName, LocalDate date,
                              String startTime, String endTime, String status, String source,
                              Integer queuePosition, String notes, Instant createdAt) {

        static HistoryItem from(HistoryRow row) {
            return new HistoryItem(row.id(), row.doctorId(), row.doctorName(), row.date(),
                    row.startTime() == null ? null : row.startTime().toString(),
                    row.endTime() == null ? null : row.endTime().toString(),
                    row.status(), row.source(), row.queuePosition(), row.notes(),
                    row.createdAt());
        }
    }

    /** Patient detail: directory fields, notes, opt-out, booking history. */
    public record PatientDetail(UUID id, String name, String phone, String nameSource,
                                String notes, boolean optedOut, Instant optedOutAt,
                                String optOutSource, long appointmentCount,
                                long upcomingCount, LocalDate lastAppointmentDate,
                                List<HistoryItem> appointments,
                                Instant createdAt, Instant updatedAt) {
    }

    /** Staff patient edit: any subset; a name edit is STAFF_ENTERED. */
    public record PatientPatch(String name, String notes, Boolean optedOut) {
    }

    /** Merge outcome: the survivor plus what moved onto it. */
    public record MergeView(PatientSummary patient, UUID mergedPatientId,
                            int appointmentsMoved, int handoffEpisodesMoved) {
    }

    /**
     * Clinic profile patch: any subset. Empty string clears address,
     * city and contact fields; empty services/faq lists clear them.
     * {@code displayName} is an alias of {@code name} (the clinic display
     * name); sending both with different values is 400.
     */
    public record ClinicProfilePatch(String name, String displayName, Integer slotDurationMins,
                                     String address, String city, String timezone,
                                     String contactPhone, String contactEmail,
                                     Long consultationFeePaise, List<String> services,
                                     List<FaqEntry> faq) {
    }

    /**
     * The versioned clinic context for the AI service (#27) and portal:
     * everything a patient-facing answer may quote, plus the profile
     * version the ETag is derived from. No patient data, ever.
     */
    public record ClinicContextView(UUID clinicId, String name, String displayName,
                                    String address, String city, String timezone,
                                    String contactPhone, String contactEmail,
                                    String displayPhone, Long consultationFeePaise,
                                    List<String> services, List<FaqEntry> faq,
                                    long profileVersion, Instant profileUpdatedAt) {
    }

    /** One audited CSV export, ready to stream as an attachment. */
    public record CsvExport(String filename, String content, int rows, boolean truncated) {
    }

    private final PortalDirectoryRepository directory;
    private final JsonSupport json;
    private final Clock clock;

    public PortalDirectoryService(PortalDirectoryRepository directory, JsonSupport json,
                                  Clock clock) {
        this.directory = directory;
        this.json = json;
        this.clock = clock;
    }

    // ---------- patient directory ----------

    /** Search by name substring or phone digits, paginated, clinic-scoped. */
    public PatientPage listPatients(ClinicPrincipal principal, String search, Boolean optedOut,
                                    int page, int size) {
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
        requirePage(page, size);
        String[] patterns = searchPatterns(search);
        List<PatientSummary> content = directory
                .listPatients(principal.clinicId(), patterns[0], patterns[1], optedOut, page, size)
                .stream().map(PatientSummary::from).toList();
        long total = directory.countPatients(principal.clinicId(), patterns[0], patterns[1],
                optedOut);
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new PatientPage(content, page, size, total, totalPages);
    }

    /** One patient with booking history; another clinic's id is 404. */
    public PatientDetail getPatient(ClinicPrincipal principal, UUID patientId, int historyLimit) {
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
        if (historyLimit < 1 || historyLimit > MAX_HISTORY_LIMIT) {
            throw PortalException.badRequest(
                    "historyLimit must be between 1 and " + MAX_HISTORY_LIMIT + ".");
        }
        PatientRow row = requirePatient(principal, patientId);
        return detailOf(principal, row, historyLimit);
    }

    /**
     * Staff edit of name (recorded STAFF_ENTERED, issue #31 provenance),
     * reception notes (empty string clears) and opt-out (source PORTAL;
     * clearing it re-enables WhatsApp messages). Audited with the changed
     * field names only.
     */
    @Transactional
    public PatientDetail patchPatient(ClinicPrincipal principal, UUID patientId,
                                      PatientPatch patch) {
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
        if (patch == null || (patch.name() == null && patch.notes() == null
                && patch.optedOut() == null)) {
            throw PortalException.badRequest(
                    "Nothing to update: send name, notes and/or optedOut.");
        }
        PatientRow row = lockPatient(principal, patientId);
        String name = row.fullName();
        String nameSource = row.nameSource();
        String notes = row.notes();
        boolean optedOut = row.optedOut();
        Instant optedOutAt = row.optedOutAt();
        String optOutSource = row.optOutSource();
        List<String> changed = new ArrayList<>();
        if (patch.name() != null) {
            name = requireName(patch.name());
            nameSource = "STAFF_ENTERED";
            changed.add("name");
        }
        if (patch.notes() != null) {
            notes = patch.notes().isBlank() ? null : patch.notes().strip();
            if (notes != null && notes.length() > 2000) {
                throw PortalException.badRequest("notes must be at most 2000 characters.");
            }
            changed.add("notes");
        }
        boolean optOutChanged = patch.optedOut() != null && patch.optedOut() != optedOut;
        if (patch.optedOut() != null) {
            optedOut = patch.optedOut();
            optedOutAt = optedOut ? clock.instant() : null;
            optOutSource = optedOut ? "PORTAL" : null;
            changed.add("optedOut");
        }
        directory.updatePatient(principal.clinicId(), patientId, name, nameSource, notes,
                optedOut, optedOutAt, optOutSource);
        audit(principal, optOutChanged && changed.size() == 1
                        ? AuditEventType.PATIENT_OPT_OUT_CHANGED
                        : AuditEventType.PATIENT_UPDATED,
                patientId, "fields=" + String.join(",", changed)
                        + (optOutChanged ? " optedOut=" + optedOut : ""));
        return detailOf(principal, requirePatient(principal, patientId), 50);
    }

    /**
     * Merges a duplicate phone-variant row into the path patient. See the
     * class doc for the rules; a non-duplicate pair is 409 and changes
     * nothing.
     */
    @Transactional
    public MergeView mergePatient(ClinicPrincipal principal, UUID patientId,
                                  UUID duplicatePatientId) {
        principal.requireRole(ClinicRole.ADMIN, ClinicRole.RECEPTION);
        if (duplicatePatientId == null) {
            throw PortalException.badRequest("duplicatePatientId is required.");
        }
        if (duplicatePatientId.equals(patientId)) {
            throw PortalException.badRequest("A patient cannot be merged into itself.");
        }
        // Lock in id order so two opposite merges cannot deadlock.
        PatientRow first = lockPatient(principal,
                patientId.compareTo(duplicatePatientId) < 0 ? patientId : duplicatePatientId);
        PatientRow second = lockPatient(principal,
                patientId.compareTo(duplicatePatientId) < 0 ? duplicatePatientId : patientId);
        PatientRow survivor = first.id().equals(patientId) ? first : second;
        PatientRow duplicate = first.id().equals(patientId) ? second : first;

        String canonical = Phone.canonical(survivor.phoneE164());
        if (canonical.isEmpty() || !canonical.equals(Phone.canonical(duplicate.phoneE164()))) {
            throw PortalException.conflict(
                    "Patients are not duplicates: their phone numbers differ.");
        }

        String name = survivor.fullName();
        String nameSource = survivor.nameSource();
        if (nameRank(duplicate) > nameRank(survivor)) {
            name = duplicate.fullName();
            nameSource = duplicate.nameSource();
        }
        String notes = mergeNotes(survivor.notes(), duplicate.notes());
        boolean optedOut = survivor.optedOut() || duplicate.optedOut();
        Instant optedOutAt = earliestOptOut(survivor, duplicate);
        String optOutSource = optedOut
                ? (survivor.optedOut() ? survivor.optOutSource() : duplicate.optOutSource())
                : null;

        int appointmentsMoved = directory.reassignAppointments(
                principal.clinicId(), duplicate.id(), survivor.id());
        int episodesMoved = directory.reassignHandoffEpisodes(
                principal.clinicId(), duplicate.id(), survivor.id(), canonical);
        directory.mergeChatSession(principal.clinicId(), duplicate.phoneE164(), canonical);
        if (!survivor.phoneE164().equals(canonical)) {
            directory.mergeChatSession(principal.clinicId(), survivor.phoneE164(), canonical);
        }
        directory.deletePatient(principal.clinicId(), duplicate.id());
        directory.updateMergedSurvivor(principal.clinicId(), survivor.id(), canonical, name,
                nameSource, notes, optedOut, optedOut ? optedOutAt : null, optOutSource);
        audit(principal, AuditEventType.PATIENT_MERGED, survivor.id(),
                "mergedPatientId=" + duplicate.id()
                        + " appointmentsMoved=" + appointmentsMoved
                        + " handoffEpisodesMoved=" + episodesMoved
                        + " optedOut=" + optedOut);
        return new MergeView(PatientSummary.from(requirePatient(principal, survivor.id())),
                duplicate.id(), appointmentsMoved, episodesMoved);
    }

    // ---------- clinic profile / AI context ----------

    /** Full clinic profile for the portal (extends the issue #35 view). */
    public ClinicView getClinic(ClinicPrincipal principal) {
        return clinicView(requireProfile(principal));
    }

    /** Versioned clinic context for the AI service; ETag from the version. */
    public ClinicContextView getClinicContext(ClinicPrincipal principal) {
        ClinicProfileRow row = requireProfile(principal);
        return new ClinicContextView(row.id(), row.name(), row.name(), row.address(),
                row.city(), row.timezone(), row.contactPhone(), row.contactEmail(),
                row.displayPhone(), row.consultationFeePaise(),
                parseServices(row.servicesJson()), parseFaq(row.faqJson()),
                row.profileVersion(), row.profileUpdatedAt());
    }

    /** Strong ETag for a profile version, e.g. {@code "clinic-profile-v3"}. */
    public static String profileEtag(long profileVersion) {
        return "\"clinic-profile-v" + profileVersion + "\"";
    }

    /**
     * ADMIN-only profile edit. Only actual changes bump the version and
     * audit; clinic info edits then reflect in bot/AI answers on the next
     * context fetch, without a deploy.
     */
    @Transactional
    public ClinicView patchClinic(ClinicPrincipal principal, ClinicProfilePatch patch) {
        principal.requireRole(ClinicRole.ADMIN);
        if (patch == null) {
            throw PortalException.badRequest("Nothing to update.");
        }
        ClinicProfileRow row = requireProfile(principal);
        String name = resolveName(patch, row.name());
        String timezone = patch.timezone() == null ? row.timezone()
                : requireTimezone(patch.timezone());
        int slotMins = patch.slotDurationMins() == null ? row.slotDurationMins()
                : requireSlotMins(patch.slotDurationMins());
        String address = clearable(patch.address(), row.address(), 500, "address");
        String city = clearable(patch.city(), row.city(), 100, "city");
        String contactPhone = patch.contactPhone() == null ? row.contactPhone()
                : patch.contactPhone().isBlank() ? null
                : requireContactPhone(patch.contactPhone());
        String contactEmail = patch.contactEmail() == null ? row.contactEmail()
                : patch.contactEmail().isBlank() ? null
                : requireContactEmail(patch.contactEmail());
        Long fee = patch.consultationFeePaise() == null ? row.consultationFeePaise()
                : requireFee(patch.consultationFeePaise());
        List<String> services = patch.services() == null ? parseServices(row.servicesJson())
                : requireServices(patch.services());
        List<FaqEntry> faq = patch.faq() == null ? parseFaq(row.faqJson())
                : requireFaq(patch.faq());

        List<String> changed = new ArrayList<>();
        if (!Objects.equals(name, row.name())) changed.add("name");
        if (!Objects.equals(timezone, row.timezone())) changed.add("timezone");
        if (slotMins != row.slotDurationMins()) changed.add("slotDurationMins");
        if (!Objects.equals(address, row.address())) changed.add("address");
        if (!Objects.equals(city, row.city())) changed.add("city");
        if (!Objects.equals(contactPhone, row.contactPhone())) changed.add("contactPhone");
        if (!Objects.equals(contactEmail, row.contactEmail())) changed.add("contactEmail");
        if (!Objects.equals(fee, row.consultationFeePaise())) changed.add("consultationFeePaise");
        if (!services.equals(parseServices(row.servicesJson()))) changed.add("services");
        if (!faq.equals(parseFaq(row.faqJson()))) changed.add("faq");
        if (changed.isEmpty()) {
            if (patch.name() == null && patch.displayName() == null
                    && patch.slotDurationMins() == null && patch.address() == null
                    && patch.city() == null && patch.timezone() == null
                    && patch.contactPhone() == null && patch.contactEmail() == null
                    && patch.consultationFeePaise() == null && patch.services() == null
                    && patch.faq() == null) {
                throw PortalException.badRequest("Nothing to update: send at least one "
                        + "profile field.");
            }
            return clinicView(row);
        }
        directory.updateClinicProfile(principal.clinicId(), name, timezone, slotMins, address,
                city, contactPhone, contactEmail, fee,
                json.toJson(services), json.toJson(faq));
        ClinicProfileRow updated = requireProfile(principal);
        audit(principal, AuditEventType.CLINIC_PROFILE_UPDATED, row.id(),
                "fields=" + String.join(",", changed)
                        + " profileVersion=" + updated.profileVersion());
        return clinicView(updated);
    }

    // ---------- CSV export (DPDP-audited, ADMIN-only) ----------

    /** Patients CSV with the directory filters; every export is audited. */
    @Transactional
    public CsvExport exportPatients(ClinicPrincipal principal, String search, Boolean optedOut) {
        principal.requireRole(ClinicRole.ADMIN);
        requireProfile(principal);
        String[] patterns = searchPatterns(search);
        List<PatientRow> rows = directory.exportPatients(principal.clinicId(), patterns[0],
                patterns[1], optedOut, MAX_EXPORT_ROWS + 1);
        boolean truncated = rows.size() > MAX_EXPORT_ROWS;
        if (truncated) {
            rows = rows.subList(0, MAX_EXPORT_ROWS);
        }
        StringBuilder csv = new StringBuilder(
                "patient_id,name,phone,name_source,opted_out,opted_out_at,notes,"
                        + "appointment_count,created_at,updated_at\r\n");
        for (PatientRow row : rows) {
            csv.append(csvRow(row.id(), row.fullName(), row.phoneE164(), row.nameSource(),
                    row.optedOut(), row.optedOutAt(), row.notes(), row.appointmentCount(),
                    row.createdAt(), row.updatedAt()));
        }
        audit(principal, AuditEventType.EXPORT_PATIENTS, principal.clinicId(),
                "rows=" + rows.size() + " truncated=" + truncated
                        + " optedOut=" + optedOut + " search=" + (search != null
                        && !search.isBlank()));
        return new CsvExport("patients-" + clinicToday(principal) + ".csv",
                csv.toString(), rows.size(), truncated);
    }

    /** Appointments CSV for a clinic-local date range; audited. */
    @Transactional
    public CsvExport exportAppointments(ClinicPrincipal principal, LocalDate from, LocalDate to) {
        principal.requireRole(ClinicRole.ADMIN);
        ClinicProfileRow profile = requireProfile(principal);
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of(profile.timezone())));
        LocalDate end = to == null ? today : to;
        LocalDate start = from == null ? end.minusDays(89) : from;
        if (start.isAfter(end)) {
            throw PortalException.badRequest("from must not be after to.");
        }
        if (start.plusDays(MAX_EXPORT_RANGE_DAYS).isBefore(end)) {
            throw PortalException.badRequest(
                    "Export range must be at most " + MAX_EXPORT_RANGE_DAYS + " days.");
        }
        List<AppointmentExportRow> rows = directory.exportAppointments(
                principal.clinicId(), start, end, MAX_EXPORT_ROWS + 1);
        boolean truncated = rows.size() > MAX_EXPORT_ROWS;
        if (truncated) {
            rows = rows.subList(0, MAX_EXPORT_ROWS);
        }
        StringBuilder csv = new StringBuilder(
                "appointment_id,date,start_time,end_time,doctor_name,patient_name,"
                        + "patient_phone,patient_opted_out,status,source,queue_position,"
                        + "notes,created_at\r\n");
        for (AppointmentExportRow row : rows) {
            csv.append(csvRow(row.id(), row.date(), row.startTime(), row.endTime(),
                    row.doctorName(), row.patientName(), row.patientPhone(),
                    row.patientOptedOut(), row.status(), row.source(), row.queuePosition(),
                    row.notes(), row.createdAt()));
        }
        audit(principal, AuditEventType.EXPORT_APPOINTMENTS, principal.clinicId(),
                "rows=" + rows.size() + " truncated=" + truncated
                        + " from=" + start + " to=" + end);
        return new CsvExport("appointments-" + start.format(CSV_DATE) + "_to_"
                + end.format(CSV_DATE) + ".csv", csv.toString(), rows.size(), truncated);
    }

    // ---------- helpers ----------

    private PatientDetail detailOf(ClinicPrincipal principal, PatientRow row, int historyLimit) {
        ClinicProfileRow profile = requireProfile(principal);
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of(profile.timezone())));
        List<HistoryItem> history = directory
                .patientHistory(principal.clinicId(), row.id(), historyLimit)
                .stream().map(HistoryItem::from).toList();
        long upcoming = directory.countUpcoming(principal.clinicId(), row.id(), today);
        return new PatientDetail(row.id(), row.fullName(), row.phoneE164(), row.nameSource(),
                row.notes(), row.optedOut(), row.optedOutAt(), row.optOutSource(),
                row.appointmentCount(), upcoming, row.lastAppointmentDate(), history,
                row.createdAt(), row.updatedAt());
    }

    private ClinicView clinicView(ClinicProfileRow row) {
        return new ClinicView(row.id(), row.name(), row.timezone(), row.displayPhone(),
                row.slotDurationMins(), row.name(), row.address(), row.city(),
                row.contactPhone(), row.contactEmail(), row.consultationFeePaise(),
                parseServices(row.servicesJson()), parseFaq(row.faqJson()),
                row.profileVersion(), row.profileUpdatedAt());
    }

    private PatientRow requirePatient(ClinicPrincipal principal, UUID patientId) {
        if (patientId == null) {
            throw PortalException.notFound("Patient not found in this clinic.");
        }
        return directory.findPatient(principal.clinicId(), patientId)
                .orElseThrow(() -> PortalException.notFound(
                        "Patient not found in this clinic."));
    }

    private PatientRow lockPatient(ClinicPrincipal principal, UUID patientId) {
        if (patientId == null) {
            throw PortalException.notFound("Patient not found in this clinic.");
        }
        return directory.lockPatient(principal.clinicId(), patientId)
                .orElseThrow(() -> PortalException.notFound(
                        "Patient not found in this clinic."));
    }

    private ClinicProfileRow requireProfile(ClinicPrincipal principal) {
        return directory.findClinicProfile(principal.clinicId())
                .orElseThrow(() -> PortalException.notFound("Clinic not found."));
    }

    private LocalDate clinicToday(ClinicPrincipal principal) {
        ClinicProfileRow profile = requireProfile(principal);
        return LocalDate.now(clock.withZone(ZoneId.of(profile.timezone())));
    }

    private void audit(ClinicPrincipal principal, AuditEventType type, UUID entityId,
                       String detail) {
        directory.recordAudit(principal.clinicId(), principal.userId(), principal.name(),
                principal.role().name(), type, entityId, detail);
    }

    private static void requirePage(int page, int size) {
        if (page < 0) {
            throw PortalException.badRequest("page must be 0 or greater.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw PortalException.badRequest(
                    "size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
    }

    /**
     * Escaped LIKE patterns for a directory search: name substring
     * (case-insensitive) or phone-digit substring, so reception can type
     * "asha", "98831" or "+91 98831". Null patterns mean no search.
     */
    static String[] searchPatterns(String search) {
        if (search == null || search.isBlank()) {
            return new String[] {null, null};
        }
        if (search.length() > 100) {
            throw PortalException.badRequest("search must be at most 100 characters.");
        }
        String term = search.strip().toLowerCase(Locale.ROOT);
        String digits = Phone.digits(search);
        String phonePattern = digits.isEmpty()
                ? "%\u0000%" : "%" + escapeLike(digits) + "%";
        return new String[] {"%" + escapeLike(term) + "%", phonePattern};
    }

    private static String escapeLike(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String requireName(String name) {
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty() || trimmed.length() > 150) {
            throw PortalException.badRequest("Patient name must be 1-150 characters.");
        }
        return trimmed;
    }

    private static int nameRank(PatientRow row) {
        if (row.fullName() == null || row.fullName().isBlank()) {
            return 0;
        }
        return switch (row.nameSource() == null ? "" : row.nameSource()) {
            case "PATIENT_CONFIRMED" -> 3;
            case "STAFF_ENTERED" -> 2;
            case "WHATSAPP_PROFILE" -> 1;
            default -> 1;
        };
    }

    private static String mergeNotes(String survivor, String duplicate) {
        if (duplicate == null || duplicate.isBlank()) {
            return survivor;
        }
        if (survivor == null || survivor.isBlank()) {
            return duplicate;
        }
        return survivor.equals(duplicate) ? survivor : survivor + "\n" + duplicate;
    }

    private static Instant earliestOptOut(PatientRow a, PatientRow b) {
        if (a.optedOut() && b.optedOut()) {
            if (a.optedOutAt() == null) return b.optedOutAt();
            if (b.optedOutAt() == null) return a.optedOutAt();
            return a.optedOutAt().isBefore(b.optedOutAt()) ? a.optedOutAt() : b.optedOutAt();
        }
        return a.optedOut() ? a.optedOutAt() : b.optedOutAt();
    }

    private static String resolveName(ClinicProfilePatch patch, String current) {
        String fromName = patch.name() == null ? null : requireClinicName(patch.name());
        String fromDisplay = patch.displayName() == null ? null
                : requireClinicName(patch.displayName());
        if (fromName != null && fromDisplay != null && !fromName.equals(fromDisplay)) {
            throw PortalException.badRequest(
                    "name and displayName differ; send only one.");
        }
        return fromName != null ? fromName : fromDisplay != null ? fromDisplay : current;
    }

    private static String requireClinicName(String name) {
        String trimmed = name.strip();
        if (trimmed.isEmpty() || trimmed.length() > 150) {
            throw PortalException.badRequest("Clinic name must be 1-150 characters.");
        }
        return trimmed;
    }

    private static String requireTimezone(String timezone) {
        String trimmed = timezone.strip();
        try {
            return ZoneId.of(trimmed).getId();
        } catch (RuntimeException e) {
            throw PortalException.badRequest(
                    "timezone must be an IANA zone id, e.g. Asia/Kolkata.");
        }
    }

    private static int requireSlotMins(int value) {
        if (value < 1 || value > 240) {
            throw PortalException.badRequest(
                    "slotDurationMins must be between 1 and 240 minutes.");
        }
        return value;
    }

    private static String clearable(String value, String current, int max, String field) {
        if (value == null) {
            return current;
        }
        if (value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.length() > max) {
            throw PortalException.badRequest(
                    field + " must be at most " + max + " characters.");
        }
        return trimmed;
    }

    private static String requireContactPhone(String phone) {
        String canonical = Phone.canonical(phone);
        if (!canonical.matches("\\+[1-9]\\d{7,14}")) {
            throw PortalException.badRequest("contactPhone is not a valid phone number.");
        }
        return canonical;
    }

    private static String requireContactEmail(String email) {
        // Manual shape check, no regex on user input (CodeQL polynomial-ReDoS).
        String trimmed = email.strip().toLowerCase(Locale.ROOT);
        int at = trimmed.indexOf('@');
        int dot = trimmed.lastIndexOf('.');
        boolean valid = trimmed.length() <= 254 && at > 0 && at == trimmed.lastIndexOf('@')
                && dot > at + 1 && dot < trimmed.length() - 1
                && trimmed.chars().noneMatch(Character::isWhitespace);
        if (!valid) {
            throw PortalException.badRequest("contactEmail is not a valid email address.");
        }
        return trimmed;
    }

    private static Long requireFee(Long feePaise) {
        if (feePaise < 0 || feePaise > 100_000_000L) {
            throw PortalException.badRequest(
                    "consultationFeePaise must be between 0 and 100000000.");
        }
        return feePaise;
    }

    private static List<String> requireServices(List<String> services) {
        if (services.size() > MAX_SERVICES) {
            throw PortalException.badRequest(
                    "services must have at most " + MAX_SERVICES + " entries.");
        }
        List<String> cleaned = new ArrayList<>();
        for (String service : services) {
            String trimmed = service == null ? "" : service.strip();
            if (trimmed.isEmpty() || trimmed.length() > 150) {
                throw PortalException.badRequest(
                        "Each service must be 1-150 characters.");
            }
            if (!cleaned.contains(trimmed)) {
                cleaned.add(trimmed);
            }
        }
        return cleaned;
    }

    private static List<FaqEntry> requireFaq(List<FaqEntry> faq) {
        if (faq.size() > MAX_FAQ_ENTRIES) {
            throw PortalException.badRequest(
                    "faq must have at most " + MAX_FAQ_ENTRIES + " entries.");
        }
        List<FaqEntry> cleaned = new ArrayList<>();
        for (FaqEntry entry : faq) {
            String question = entry == null || entry.question() == null
                    ? "" : entry.question().strip();
            String answer = entry == null || entry.answer() == null
                    ? "" : entry.answer().strip();
            if (question.isEmpty() || question.length() > 300
                    || answer.isEmpty() || answer.length() > 2000) {
                throw PortalException.badRequest("Each FAQ entry needs a question "
                        + "(1-300 chars) and an answer (1-2000 chars).");
            }
            cleaned.add(new FaqEntry(question, answer));
        }
        return cleaned;
    }

    private List<String> parseServices(String servicesJson) {
        if (servicesJson == null || servicesJson.isBlank()) {
            return List.of();
        }
        try {
            return json.fromJson(servicesJson, new TypeReference<List<String>>() {
            });
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private List<FaqEntry> parseFaq(String faqJson) {
        if (faqJson == null || faqJson.isBlank()) {
            return List.of();
        }
        try {
            return json.fromJson(faqJson, new TypeReference<List<FaqEntry>>() {
            });
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * RFC 4180 row with spreadsheet formula-injection guard: a cell
     * starting with =, +, -, @, tab or CR is prefixed with a quote so a
     * patient name/notes can never execute as a formula in Excel/Sheets.
     */
    static String csvRow(Object... cells) {
        StringBuilder row = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                row.append(',');
            }
            String value = cells[i] == null ? "" : String.valueOf(cells[i]);
            if (!value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0) {
                value = "'" + value;
            }
            if (value.contains(",") || value.contains("\"")
                    || value.contains("\n") || value.contains("\r")) {
                value = "\"" + value.replace("\"", "\"\"") + "\"";
            }
            row.append(value);
        }
        return row.append("\r\n").toString();
    }
}
