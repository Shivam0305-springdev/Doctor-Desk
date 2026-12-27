package com.shivam.doctordesk.portal;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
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
import com.shivam.doctordesk.portal.PortalScheduleService.GenerationView;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotChangeView;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotPatch;
import com.shivam.doctordesk.portal.PortalScheduleService.SlotView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * Clinic-portal slot-window management (issue #35): generated windows
 * with booked/capacity, staff capacity/close edits on one window, and
 * manual idempotent generation. Clinic and role come from the JWT
 * (see {@link PortalDoctorController}); ADMIN/RECEPTION manage every
 * doctor's slots, a DOCTOR user only their own.
 *
 * <pre>
 * GET   /api/slots?doctorId=&amp;from=&amp;to=   generated windows, booked/capacity
 * PATCH /api/slots/{id}                       {capacity?, closed?, acknowledgeBookings?, resetToTemplate?}
 * POST  /api/slots/generate                   {doctorId?, horizonDays?} idempotent
 * </pre>
 *
 * <p>PATCH behaviour with bookings (defined for #35): shrinking
 * capacity below the booked count is rejected 409; closing a window
 * with live bookings is rejected 409 unless
 * {@code acknowledgeBookings=true}, in which case existing bookings
 * stand, no new bookings are taken, and the response lists the
 * affected bookings. Capacity/close edits are manual overrides
 * template generation will not undo until {@code resetToTemplate}.
 */
@RestController
@RequestMapping("/api/slots")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION', 'DOCTOR')")
public class PortalSlotController {

    private final PortalScheduleService schedules;

    public PortalSlotController(PortalScheduleService schedules) {
        this.schedules = schedules;
    }

    /** Slot patch; see class javadoc for the bookings behaviour. */
    public record PatchSlotRequest(
            @Min(1) Integer capacity,
            Boolean closed,
            Boolean acknowledgeBookings,
            Boolean resetToTemplate) {

        SlotPatch toPatch() {
            return new SlotPatch(capacity, closed, acknowledgeBookings, resetToTemplate);
        }
    }

    /** Manual generation; both fields optional (whole clinic, configured horizon). */
    public record GenerateRequest(UUID doctorId, @Min(1) @Max(90) Integer horizonDays) {
    }

    @GetMapping
    public List<SlotView> listSlots(
            @RequestParam(required = false) UUID doctorId,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return schedules.listSlots(ClinicPrincipal.requireCurrent(), doctorId, from, to);
    }

    @PatchMapping("/{slotId}")
    public SlotChangeView patchSlot(@PathVariable UUID slotId,
                                    @Valid @RequestBody PatchSlotRequest request) {
        return schedules.patchSlot(ClinicPrincipal.requireCurrent(), slotId, request.toPatch());
    }

    /** Idempotent: re-running creates no duplicates and never resets bookings. */
    @PostMapping("/generate")
    public GenerationView generate(@Valid @RequestBody(required = false) GenerateRequest request) {
        GenerateRequest body = request == null ? new GenerateRequest(null, null) : request;
        return schedules.generate(ClinicPrincipal.requireCurrent(), body.doctorId(),
                body.horizonDays());
    }
}
