package com.shivam.doctordesk.admin;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.booking.DoctorScheduleService;
import com.shivam.doctordesk.booking.DoctorScheduleService.HolidayChange;
import com.shivam.doctordesk.booking.DoctorScheduleService.TemplateChange;
import com.shivam.doctordesk.booking.ScheduleGenerationService;
import com.shivam.doctordesk.booking.ScheduleGenerationService.GenerationSummary;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ClinicHoliday;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ScheduleTemplate;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Admin API for doctor schedule templates, clinic holidays, and manual slot
 * generation (issue #32). This is the pilot seed/admin path: staff define a
 * doctor's recurring week here and bookable windows are generated from it
 * automatically (see {@code ScheduleGenerationService}); the clinic-portal
 * UI comes later.
 *
 * <pre>
 * POST   /api/admin/clinics/{clinicId}/doctor-schedules            create template (201)
 * GET    /api/admin/clinics/{clinicId}/doctor-schedules            list (?doctorId=&amp;activeOnly=)
 * GET    /api/admin/clinics/{clinicId}/doctor-schedules/{id}       one template
 * PUT    /api/admin/clinics/{clinicId}/doctor-schedules/{id}       replace editable fields
 * DELETE /api/admin/clinics/{clinicId}/doctor-schedules/{id}       deactivate (soft delete)
 * POST   /api/admin/clinics/{clinicId}/clinic-holidays             create holiday (201)
 * GET    /api/admin/clinics/{clinicId}/clinic-holidays             list (?from=&amp;to=)
 * DELETE /api/admin/clinics/{clinicId}/clinic-holidays/{id}        remove holiday
 * POST   /api/admin/clinics/{clinicId}/slot-generation/run         generate/reconcile now
 * </pre>
 *
 * <p>Every endpoint requires the admin API key (see
 * {@link AdminApiKeyInterceptor}) and validates the clinic is active.
 * Mutations reconcile generated windows immediately in the same transaction
 * and return the generation counts, so staff can see the effect: template
 * changes apply to future unbooked windows only, booked windows are never
 * modified, and holidays/unavailability produce no windows. Split shifts are
 * several templates for one day; a weekly off day has none. Errors are
 * RFC 9457 {@code application/problem+json} (see
 * {@link AdminApiExceptionHandler}): 400 invalid/overlapping template, 404
 * unknown clinic/doctor/template/holiday.
 */
@RestController
@RequestMapping("/api/admin/clinics/{clinicId}")
public class AdminScheduleController {

    private final DoctorScheduleService schedules;
    private final ScheduleGenerationService generation;
    private final ClinicRepository clinics;

    public AdminScheduleController(DoctorScheduleService schedules,
                                   ScheduleGenerationService generation,
                                   ClinicRepository clinics) {
        this.schedules = schedules;
        this.generation = generation;
        this.clinics = clinics;
    }

    /**
     * Create-template request. {@code effectiveTo} null means open-ended;
     * {@code active} defaults to true when omitted.
     */
    public record CreateTemplateRequest(
            @NotNull UUID doctorId,
            @NotNull DayOfWeek dayOfWeek,
            @NotBlank @Size(max = 30) String windowCode,
            @NotNull LocalTime startTime,
            @NotNull LocalTime endTime,
            @Min(1) int capacity,
            @NotNull LocalDate effectiveFrom,
            LocalDate effectiveTo,
            Boolean active) {

        @AssertTrue(message = "startTime must be before endTime")
        public boolean isTimeRangeValid() {
            return startTime == null || endTime == null || startTime.isBefore(endTime);
        }

        @AssertTrue(message = "effectiveTo must not be before effectiveFrom")
        public boolean isEffectiveRangeValid() {
            return effectiveFrom == null || effectiveTo == null || !effectiveTo.isBefore(effectiveFrom);
        }

        boolean activeOrDefault() {
            return active == null || active;
        }
    }

    /** Replace-template request; clinic and doctor never move. */
    public record UpdateTemplateRequest(
            @NotNull DayOfWeek dayOfWeek,
            @NotBlank @Size(max = 30) String windowCode,
            @NotNull LocalTime startTime,
            @NotNull LocalTime endTime,
            @Min(1) int capacity,
            @NotNull LocalDate effectiveFrom,
            LocalDate effectiveTo,
            Boolean active) {

        @AssertTrue(message = "startTime must be before endTime")
        public boolean isTimeRangeValid() {
            return startTime == null || endTime == null || startTime.isBefore(endTime);
        }

        @AssertTrue(message = "effectiveTo must not be before effectiveFrom")
        public boolean isEffectiveRangeValid() {
            return effectiveFrom == null || effectiveTo == null || !effectiveTo.isBefore(effectiveFrom);
        }

        boolean activeOrDefault() {
            return active == null || active;
        }
    }

    public record TemplateResponse(
            UUID id, UUID clinicId, UUID doctorId, DayOfWeek dayOfWeek, String windowCode,
            LocalTime startTime, LocalTime endTime, int capacity,
            LocalDate effectiveFrom, LocalDate effectiveTo, boolean active,
            Instant createdAt, Instant updatedAt) {

        static TemplateResponse from(ScheduleTemplate template) {
            return new TemplateResponse(template.id(), template.clinicId(), template.doctorId(),
                    template.dayOfWeek(), template.windowCode(), template.startTime(),
                    template.endTime(), template.capacity(), template.effectiveFrom(),
                    template.effectiveTo(), template.active(), template.createdAt(),
                    template.updatedAt());
        }
    }

    /** Generation counts returned with every mutation and manual run. */
    public record GenerationResponse(
            int clinics, int doctors, int created, int updated, int cancelled,
            int skippedUnavailable, int skippedHoliday, int existing, int failures,
            long durationMillis) {

        static GenerationResponse from(GenerationSummary summary) {
            return new GenerationResponse(summary.clinics(), summary.doctors(), summary.created(),
                    summary.updated(), summary.cancelled(), summary.skippedUnavailable(),
                    summary.skippedHoliday(), summary.existing(), summary.failures(),
                    summary.durationMillis());
        }
    }

    public record TemplateChangeResponse(TemplateResponse template, GenerationResponse generation) {
        static TemplateChangeResponse from(TemplateChange change) {
            return new TemplateChangeResponse(TemplateResponse.from(change.template()),
                    GenerationResponse.from(change.generation()));
        }
    }

    public record CreateHolidayRequest(
            @NotNull LocalDate holidayDate,
            @NotBlank @Size(max = 150) String name) {
    }

    public record HolidayResponse(
            UUID id, UUID clinicId, LocalDate holidayDate, String name,
            Instant createdAt, Instant updatedAt) {

        static HolidayResponse from(ClinicHoliday holiday) {
            return new HolidayResponse(holiday.id(), holiday.clinicId(), holiday.holidayDate(),
                    holiday.name(), holiday.createdAt(), holiday.updatedAt());
        }
    }

    public record HolidayChangeResponse(HolidayResponse holiday, GenerationResponse generation) {
        static HolidayChangeResponse from(HolidayChange change) {
            return new HolidayChangeResponse(HolidayResponse.from(change.holiday()),
                    GenerationResponse.from(change.generation()));
        }
    }

    // ---------- templates ----------

    @PostMapping("/doctor-schedules")
    public ResponseEntity<TemplateChangeResponse> createTemplate(
            @PathVariable UUID clinicId, @Valid @RequestBody CreateTemplateRequest request) {
        Clinic clinic = requireActiveClinic(clinicId);
        TemplateChange change = schedules.createTemplate(clinic, request.doctorId(),
                request.dayOfWeek(), request.windowCode(), request.startTime(), request.endTime(),
                request.capacity(), request.effectiveFrom(), request.effectiveTo(),
                request.activeOrDefault());
        return ResponseEntity.status(HttpStatus.CREATED).body(TemplateChangeResponse.from(change));
    }

    @GetMapping("/doctor-schedules")
    public List<TemplateResponse> listTemplates(
            @PathVariable UUID clinicId,
            @RequestParam(required = false) UUID doctorId,
            @RequestParam(defaultValue = "false") boolean activeOnly) {
        Clinic clinic = requireActiveClinic(clinicId);
        return schedules.listTemplates(clinic, doctorId, activeOnly).stream()
                .map(TemplateResponse::from)
                .toList();
    }

    @GetMapping("/doctor-schedules/{templateId}")
    public TemplateResponse getTemplate(@PathVariable UUID clinicId,
                                        @PathVariable UUID templateId) {
        Clinic clinic = requireActiveClinic(clinicId);
        return TemplateResponse.from(schedules.getTemplate(clinic, templateId));
    }

    @PutMapping("/doctor-schedules/{templateId}")
    public TemplateChangeResponse updateTemplate(
            @PathVariable UUID clinicId, @PathVariable UUID templateId,
            @Valid @RequestBody UpdateTemplateRequest request) {
        Clinic clinic = requireActiveClinic(clinicId);
        TemplateChange change = schedules.updateTemplate(clinic, templateId, request.dayOfWeek(),
                request.windowCode(), request.startTime(), request.endTime(), request.capacity(),
                request.effectiveFrom(), request.effectiveTo(), request.activeOrDefault());
        return TemplateChangeResponse.from(change);
    }

    /** Deactivates the template; generated unbooked windows are cancelled. */
    @DeleteMapping("/doctor-schedules/{templateId}")
    public TemplateChangeResponse deactivateTemplate(@PathVariable UUID clinicId,
                                                     @PathVariable UUID templateId) {
        Clinic clinic = requireActiveClinic(clinicId);
        return TemplateChangeResponse.from(schedules.deactivateTemplate(clinic, templateId));
    }

    // ---------- holidays ----------

    @PostMapping("/clinic-holidays")
    public ResponseEntity<HolidayChangeResponse> createHoliday(
            @PathVariable UUID clinicId, @Valid @RequestBody CreateHolidayRequest request) {
        Clinic clinic = requireActiveClinic(clinicId);
        HolidayChange change = schedules.createHoliday(clinic, request.holidayDate(), request.name());
        return ResponseEntity.status(HttpStatus.CREATED).body(HolidayChangeResponse.from(change));
    }

    @GetMapping("/clinic-holidays")
    public List<HolidayResponse> listHolidays(
            @PathVariable UUID clinicId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Clinic clinic = requireActiveClinic(clinicId);
        return schedules.listHolidays(clinic, from, to).stream()
                .map(HolidayResponse::from)
                .toList();
    }

    @DeleteMapping("/clinic-holidays/{holidayId}")
    public HolidayChangeResponse deleteHoliday(@PathVariable UUID clinicId,
                                               @PathVariable UUID holidayId) {
        Clinic clinic = requireActiveClinic(clinicId);
        return HolidayChangeResponse.from(schedules.deleteHoliday(clinic, holidayId));
    }

    // ---------- manual generation ----------

    /** Runs generation/reconciliation for this clinic now (idempotent). */
    @PostMapping("/slot-generation/run")
    public GenerationResponse runGeneration(@PathVariable UUID clinicId) {
        Clinic clinic = requireActiveClinic(clinicId);
        return GenerationResponse.from(generation.generateClinic(clinic));
    }

    private Clinic requireActiveClinic(UUID clinicId) {
        return clinics.findActiveById(clinicId)
                .orElseThrow(() -> new ClinicNotFoundException(
                        "clinic " + clinicId + " not found or not active"));
    }
}
