package com.shivam.doctordesk.portal;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorPatch;
import com.shivam.doctordesk.portal.PortalScheduleService.DoctorView;
import com.shivam.doctordesk.portal.PortalScheduleService.ImpactView;
import com.shivam.doctordesk.portal.PortalScheduleService.ScheduleCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.ScheduleView;
import com.shivam.doctordesk.portal.PortalScheduleService.SingleTemplateCommand;
import com.shivam.doctordesk.portal.PortalScheduleService.TemplateChangeView;
import com.shivam.doctordesk.portal.PortalScheduleService.TemplateCommand;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Clinic-portal doctor + weekly-schedule management (issue #35). Every
 * endpoint requires a clinic JWT; the clinic (tenant) and role come
 * from the token — there is no {@code clinic_id} in any path, query or
 * body, and one sent by a client is ignored. ADMIN/RECEPTION manage
 * every doctor; a DOCTOR user only their own record/schedule (enforced
 * again in {@link PortalScheduleService}). Another clinic's ids answer
 * 404, role denial 403, state conflicts 409, all as RFC 9457
 * problem+json.
 *
 * <pre>
 * GET    /api/doctors?activeOnly=
 * POST   /api/doctors                              onboard doctor (201)
 * GET    /api/doctors/{id}
 * PATCH  /api/doctors/{id}                         partial edit (PUT alias)
 * DELETE /api/doctors/{id}                         deactivate (soft delete)
 * GET    /api/doctors/{id}/schedule                weekly template
 * PUT    /api/doctors/{id}/schedule                replace whole week
 * POST   /api/doctors/{id}/schedule/preview        impact preview, no save
 * POST   /api/doctors/{id}/schedule/templates      add one window (201)
 * PATCH  /api/doctors/{id}/schedule/templates/{templateId}
 * DELETE /api/doctors/{id}/schedule/templates/{templateId}
 * </pre>
 *
 * <p>Schedule windows carry {@code dayOfWeek}, {@code startTime}/
 * {@code endTime} (aliases {@code start}/{@code end}, clinic-local
 * {@code HH:mm}), optional {@code windowCode} (derived when omitted),
 * optional {@code capacity} (derived as
 * {@code floor(windowMinutes / consultMins)} when omitted), optional
 * effective dates and {@code active}. Split shifts are several windows
 * for one day; overlapping active windows are 400.
 */
@RestController
@RequestMapping("/api/doctors")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION', 'DOCTOR')")
public class PortalDoctorController {

    private final PortalScheduleService schedules;

    public PortalDoctorController(PortalScheduleService schedules) {
        this.schedules = schedules;
    }

    /** Onboard-doctor request; {@code consultMins} defaults to the clinic slot length. */
    public record CreateDoctorRequest(
            @NotBlank @Size(max = 150) String name,
            @JsonAlias("specialisation") @Size(max = 100) String specialization,
            @Min(1) @Max(240) Integer consultMins,
            Boolean active) {

        DoctorCommand toCommand() {
            return new DoctorCommand(name, specialization, consultMins, active);
        }
    }

    /** Partial doctor edit; omitted fields keep their values. */
    public record UpdateDoctorRequest(
            @Size(max = 150) String name,
            @JsonAlias("specialisation") @Size(max = 100) String specialization,
            @Min(1) @Max(240) Integer consultMins,
            Boolean active) {

        DoctorPatch toPatch() {
            return new DoctorPatch(name, specialization, consultMins, active);
        }
    }

    /** One proposed template window; see class javadoc for derivation rules. */
    public record TemplateWindowRequest(
            UUID id,
            DayOfWeek dayOfWeek,
            @Size(max = 30) String windowCode,
            @JsonAlias("start") LocalTime startTime,
            @JsonAlias("end") LocalTime endTime,
            @Min(1) Integer capacity,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            Boolean active) {

        TemplateCommand toCommand() {
            return new TemplateCommand(id, dayOfWeek, windowCode, startTime, endTime,
                    capacity, effectiveFrom, effectiveTo, active);
        }
    }

    /**
     * Whole-week schedule save/preview. {@code consultMins} is persisted
     * on the doctor and drives capacity derivation for windows without
     * an explicit {@code capacity}.
     */
    public record ScheduleRequest(
            @Min(1) @Max(240) Integer consultMins,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            List<@Valid TemplateWindowRequest> templates) {

        ScheduleCommand toCommand() {
            return new ScheduleCommand(consultMins, effectiveFrom, effectiveTo,
                    templates == null ? null
                            : templates.stream().map(TemplateWindowRequest::toCommand).toList());
        }
    }

    /** Single-template create/edit; edit is partial-friendly. */
    public record SingleTemplateRequest(
            @Min(1) @Max(240) Integer consultMins,
            DayOfWeek dayOfWeek,
            @Size(max = 30) String windowCode,
            @JsonAlias("start") LocalTime startTime,
            @JsonAlias("end") LocalTime endTime,
            @Min(1) Integer capacity,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            Boolean active) {

        SingleTemplateCommand toCommand() {
            return new SingleTemplateCommand(consultMins, dayOfWeek, windowCode, startTime,
                    endTime, capacity, effectiveFrom, effectiveTo, active);
        }
    }

    // ---------- doctors ----------

    @GetMapping
    public List<DoctorView> listDoctors(
            @RequestParam(defaultValue = "false") boolean activeOnly) {
        return schedules.listDoctors(ClinicPrincipal.requireCurrent(), activeOnly);
    }

    @PostMapping
    public ResponseEntity<DoctorView> createDoctor(
            @Valid @RequestBody CreateDoctorRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(schedules.createDoctor(
                ClinicPrincipal.requireCurrent(), request.toCommand()));
    }

    @GetMapping("/{doctorId}")
    public DoctorView getDoctor(@PathVariable UUID doctorId) {
        return schedules.getDoctor(ClinicPrincipal.requireCurrent(), doctorId);
    }

    @PatchMapping("/{doctorId}")
    public DoctorView updateDoctor(@PathVariable UUID doctorId,
                                   @Valid @RequestBody UpdateDoctorRequest request) {
        return schedules.updateDoctor(ClinicPrincipal.requireCurrent(), doctorId,
                request.toPatch());
    }

    /** PUT alias of the partial edit, for clients that save the whole form. */
    @PutMapping("/{doctorId}")
    public DoctorView replaceDoctor(@PathVariable UUID doctorId,
                                    @Valid @RequestBody UpdateDoctorRequest request) {
        return schedules.updateDoctor(ClinicPrincipal.requireCurrent(), doctorId,
                request.toPatch());
    }

    /** Deactivates the doctor; booked windows stand and are warned about. */
    @DeleteMapping("/{doctorId}")
    public DoctorView deleteDoctor(@PathVariable UUID doctorId) {
        return schedules.deleteDoctor(ClinicPrincipal.requireCurrent(), doctorId);
    }

    // ---------- schedule ----------

    @GetMapping("/{doctorId}/schedule")
    public ScheduleView getSchedule(@PathVariable UUID doctorId) {
        return schedules.getSchedule(ClinicPrincipal.requireCurrent(), doctorId);
    }

    @PutMapping("/{doctorId}/schedule")
    public ScheduleView replaceSchedule(@PathVariable UUID doctorId,
                                        @Valid @RequestBody ScheduleRequest request) {
        return schedules.replaceSchedule(ClinicPrincipal.requireCurrent(), doctorId,
                request.toCommand());
    }

    /** Same body as the PUT; returns affected future windows/bookings, saves nothing. */
    @PostMapping("/{doctorId}/schedule/preview")
    public ImpactView previewSchedule(@PathVariable UUID doctorId,
                                      @Valid @RequestBody ScheduleRequest request) {
        return schedules.previewSchedule(ClinicPrincipal.requireCurrent(), doctorId,
                request.toCommand());
    }

    @PostMapping("/{doctorId}/schedule/templates")
    public ResponseEntity<TemplateChangeView> createTemplate(
            @PathVariable UUID doctorId, @Valid @RequestBody SingleTemplateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(schedules.createTemplate(
                ClinicPrincipal.requireCurrent(), doctorId, request.toCommand()));
    }

    @PatchMapping("/{doctorId}/schedule/templates/{templateId}")
    public TemplateChangeView updateTemplate(@PathVariable UUID doctorId,
                                             @PathVariable UUID templateId,
                                             @Valid @RequestBody SingleTemplateRequest request) {
        return schedules.updateTemplate(ClinicPrincipal.requireCurrent(), doctorId, templateId,
                request.toCommand());
    }

    @DeleteMapping("/{doctorId}/schedule/templates/{templateId}")
    public TemplateChangeView deleteTemplate(@PathVariable UUID doctorId,
                                             @PathVariable UUID templateId) {
        return schedules.deleteTemplate(ClinicPrincipal.requireCurrent(), doctorId, templateId);
    }
}
