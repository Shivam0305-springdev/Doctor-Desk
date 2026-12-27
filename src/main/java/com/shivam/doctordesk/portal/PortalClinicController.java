package com.shivam.doctordesk.portal;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicPatch;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * Clinic settings for the portal (issue #35 frontend contract):
 * {@code slotDurationMins} is the clinic default consult length — a new
 * doctor's {@code consultMins} starts from it, and schedule capacity
 * derives from {@code consultMins}. The clinic comes from the JWT;
 * reads are for every role, edits are ADMIN-only (enforced in
 * {@link PortalScheduleService}).
 *
 * <pre>
 * GET   /api/clinic
 * PATCH /api/clinic   {name?, slotDurationMins?}
 * </pre>
 */
@RestController
@RequestMapping("/api/clinic")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION', 'DOCTOR')")
public class PortalClinicController {

    private final PortalScheduleService schedules;

    public PortalClinicController(PortalScheduleService schedules) {
        this.schedules = schedules;
    }

    public record PatchClinicRequest(
            @Size(max = 150) String name,
            @Min(1) @Max(240) Integer slotDurationMins) {

        ClinicPatch toPatch() {
            return new ClinicPatch(name, slotDurationMins);
        }
    }

    @GetMapping
    public ClinicView getClinic() {
        return schedules.getClinic(ClinicPrincipal.requireCurrent());
    }

    @PatchMapping
    public ClinicView patchClinic(@Valid @RequestBody PatchClinicRequest request) {
        return schedules.patchClinic(ClinicPrincipal.requireCurrent(), request.toPatch());
    }
}
