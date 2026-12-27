package com.shivam.doctordesk.portal;

import java.util.UUID;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.portal.PortalDirectoryService.MergeView;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientDetail;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientPage;
import com.shivam.doctordesk.portal.PortalDirectoryService.PatientPatch;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Clinic-portal patient directory for reception (issue #38). Every
 * endpoint requires a clinic JWT; the clinic (tenant), role and staff
 * identity come from the token — there is no {@code clinic_id} in any
 * path, query or body, and one sent by a client is ignored.
 * {@code ADMIN}/{@code RECEPTION} only (403 for {@code DOCTOR});
 * another clinic's patient id answers 404, a non-duplicate merge 409,
 * malformed requests 400, all RFC 9457 problem+json.
 *
 * <pre>
 * GET   /api/patients?search=&amp;optedOut=&amp;page=0&amp;size=20   directory page
 * GET   /api/patients/{id}?historyLimit=50                        detail + history
 * PATCH /api/patients/{id}  {name?, notes?, optedOut?}            staff edit
 * POST  /api/patients/{id}/merge  {duplicatePatientId}            merge duplicate
 * </pre>
 *
 * Search matches a name substring or phone digits. A name edit is
 * recorded {@code STAFF_ENTERED} (issue #31 provenance); {@code notes}
 * empty string clears reception notes; {@code optedOut} toggles the
 * WhatsApp opt-out (source PORTAL) that every outbound flow honours.
 * Merge rules are defined in {@link PortalDirectoryService}.
 */
@RestController
@RequestMapping("/api/patients")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION')")
public class PortalPatientController {

    private final PortalDirectoryService directory;

    public PortalPatientController(PortalDirectoryService directory) {
        this.directory = directory;
    }

    /** Staff patient edit; at least one field is required. */
    public record PatchPatientRequest(
            @Size(max = 150) String name,
            @Size(max = 2000) String notes,
            Boolean optedOut) {

        PatientPatch toPatch() {
            return new PatientPatch(name, notes, optedOut);
        }
    }

    /** Duplicate to merge into the path patient (the survivor). */
    public record MergePatientRequest(@NotNull UUID duplicatePatientId) {
    }

    @GetMapping
    public PatientPage list(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Boolean optedOut,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return directory.listPatients(ClinicPrincipal.requireCurrent(), search, optedOut,
                page, size);
    }

    @GetMapping("/{patientId}")
    public PatientDetail get(@PathVariable UUID patientId,
                             @RequestParam(defaultValue = "50") int historyLimit) {
        return directory.getPatient(ClinicPrincipal.requireCurrent(), patientId, historyLimit);
    }

    @PatchMapping("/{patientId}")
    public PatientDetail patch(@PathVariable UUID patientId,
                               @Valid @RequestBody PatchPatientRequest request) {
        return directory.patchPatient(ClinicPrincipal.requireCurrent(), patientId,
                request.toPatch());
    }

    @PostMapping("/{patientId}/merge")
    public MergeView merge(@PathVariable UUID patientId,
                           @Valid @RequestBody MergePatientRequest request) {
        return directory.mergePatient(ClinicPrincipal.requireCurrent(), patientId,
                request.duplicatePatientId());
    }
}
