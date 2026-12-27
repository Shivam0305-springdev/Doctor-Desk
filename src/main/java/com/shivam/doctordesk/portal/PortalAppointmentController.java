package com.shivam.doctordesk.portal;

import java.time.LocalDate;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
import com.shivam.doctordesk.booking.AppointmentSource;
import com.shivam.doctordesk.booking.AppointmentStatus;
import com.shivam.doctordesk.portal.PortalAppointmentService.AppointmentDetail;
import com.shivam.doctordesk.portal.PortalAppointmentService.DayView;
import com.shivam.doctordesk.portal.PortalAppointmentService.PageView;
import com.shivam.doctordesk.portal.PortalAppointmentService.RescheduleResponse;
import com.shivam.doctordesk.portal.PortalAppointmentService.WalkInCommand;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Clinic-portal appointment management for reception (issue #34).
 * Every endpoint requires a clinic JWT; the clinic (tenant) and role
 * come from the token — there is no {@code clinic_id} in any path, query
 * or body, and one sent by a client is ignored. ADMIN/RECEPTION manage
 * the whole clinic; a DOCTOR user only their own appointments (enforced
 * again in {@link PortalAppointmentService}). Another clinic's ids
 * answer 404, role denial 403, state conflicts 409, all as RFC 9457
 * problem+json.
 *
 * <pre>
 * GET   /api/appointments?date=&amp;doctorId=&amp;status=&amp;search=&amp;page=&amp;size=
 * GET   /api/appointments/day-view?date=&amp;doctorId=
 * GET   /api/appointments/{id}
 * POST  /api/appointments                    walk-in / portal booking (201)
 * PATCH /api/appointments/{id}/status        {status}
 * POST  /api/appointments/{id}/reschedule    {windowId, doctorId?}
 * </pre>
 */
@RestController
@RequestMapping("/api/appointments")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION', 'DOCTOR')")
public class PortalAppointmentController {

    private final PortalAppointmentService appointments;

    public PortalAppointmentController(PortalAppointmentService appointments) {
        this.appointments = appointments;
    }

    /**
     * Walk-in/portal creation. {@code source} defaults to
     * {@code WALK_IN}; {@code PORTAL} is for staff bookings made ahead
     * (phone-ins). {@code WHATSAPP} cannot be claimed by staff.
     */
    public record CreateAppointmentRequest(
            @NotBlank @Size(max = 150) String patientName,
            @NotBlank @Size(max = 20) String patientPhone,
            @NotNull UUID doctorId,
            @NotNull UUID windowId,
            AppointmentSource source,
            @Size(max = 500) String notes) {

        WalkInCommand toCommand() {
            return new WalkInCommand(patientName, patientPhone, doctorId, windowId, source,
                    notes);
        }
    }

    /** Staff status transition; target must be a staff-settable status. */
    public record ChangeStatusRequest(@NotNull AppointmentStatus status) {
    }

    /**
     * Portal reschedule target. {@code doctorId} is optional — the
     * window already names its doctor — but when sent it must match.
     */
    public record RescheduleRequest(@NotNull UUID windowId, UUID doctorId) {
    }

    @GetMapping
    public PageView list(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) UUID doctorId,
            @RequestParam(required = false) AppointmentStatus status,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return appointments.list(ClinicPrincipal.requireCurrent(), date, doctorId, status,
                search, page, size);
    }

    @GetMapping("/day-view")
    public DayView dayView(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) UUID doctorId) {
        return appointments.dayView(ClinicPrincipal.requireCurrent(), date, doctorId);
    }

    @GetMapping("/{appointmentId}")
    public AppointmentDetail get(@PathVariable UUID appointmentId) {
        return appointments.get(ClinicPrincipal.requireCurrent(), appointmentId);
    }

    @PostMapping
    public ResponseEntity<AppointmentDetail> create(
            @Valid @RequestBody CreateAppointmentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(appointments.createWalkIn(
                ClinicPrincipal.requireCurrent(), request.toCommand()));
    }

    @PatchMapping("/{appointmentId}/status")
    public AppointmentDetail changeStatus(@PathVariable UUID appointmentId,
                                          @Valid @RequestBody ChangeStatusRequest request) {
        return appointments.changeStatus(ClinicPrincipal.requireCurrent(), appointmentId,
                request.status());
    }

    @PostMapping("/{appointmentId}/reschedule")
    public RescheduleResponse reschedule(@PathVariable UUID appointmentId,
                                         @Valid @RequestBody RescheduleRequest request) {
        return appointments.reschedule(ClinicPrincipal.requireCurrent(), appointmentId,
                request.windowId(), request.doctorId());
    }
}
