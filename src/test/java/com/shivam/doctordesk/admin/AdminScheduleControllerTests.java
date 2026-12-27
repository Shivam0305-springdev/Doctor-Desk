package com.shivam.doctordesk.admin;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import com.shivam.doctordesk.booking.ClinicHolidayNotFoundException;
import com.shivam.doctordesk.booking.DoctorNotInClinicException;
import com.shivam.doctordesk.booking.DoctorScheduleService;
import com.shivam.doctordesk.booking.DoctorScheduleService.HolidayChange;
import com.shivam.doctordesk.booking.DoctorScheduleService.TemplateChange;
import com.shivam.doctordesk.booking.ScheduleGenerationService;
import com.shivam.doctordesk.booking.ScheduleGenerationService.GenerationSummary;
import com.shivam.doctordesk.booking.ScheduleTemplateNotFoundException;
import com.shivam.doctordesk.common.JsonSupport;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository;
import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Clinic;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ClinicHoliday;
import com.shivam.doctordesk.infrastructure.persistence.DoctorScheduleRepository.ScheduleTemplate;

import tools.jackson.databind.ObjectMapper;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin schedule API tests (issue #32) through MockMvc with the real API-key
 * interceptor, bean validation and ProblemDetail error handler wired, and
 * the service/clinic repositories mocked: auth, clinic scoping, request
 * validation, generation counts in mutation responses, and 400/404 mapping.
 */
class AdminScheduleControllerTests {

    private static final String API_KEY = "test-admin-key";
    private static final UUID CLINIC_ID = UUID.randomUUID();
    private static final UUID DOCTOR_ID = UUID.randomUUID();
    private static final UUID TEMPLATE_ID = UUID.randomUUID();
    private static final UUID HOLIDAY_ID = UUID.randomUUID();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 28);
    private static final String BASE = "/api/admin/clinics/" + CLINIC_ID;
    private static final Clinic CLINIC = new Clinic(CLINIC_ID, "Clinic", "pn-1",
            "+919800000000", ZoneId.of("Asia/Kolkata"), 15);
    private static final GenerationSummary SUMMARY =
            new GenerationSummary(1, 1, 3, 1, 0, 0, 0, 2, 0, 12);

    private DoctorScheduleService schedules;
    private ScheduleGenerationService generation;
    private ClinicRepository clinics;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        schedules = mock(DoctorScheduleService.class);
        generation = mock(ScheduleGenerationService.class);
        clinics = mock(ClinicRepository.class);
        when(clinics.findActiveById(CLINIC_ID)).thenReturn(Optional.of(CLINIC));
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminScheduleController(schedules, generation, clinics))
                .setControllerAdvice(new AdminApiExceptionHandler())
                .setValidator(validator)
                .addInterceptors(new AdminApiKeyInterceptor(
                        new JsonSupport(new ObjectMapper()), API_KEY))
                .build();
    }

    private ScheduleTemplate template(boolean active) {
        return new ScheduleTemplate(TEMPLATE_ID, CLINIC_ID, DOCTOR_ID, DayOfWeek.MONDAY,
                "MORNING_10_11", LocalTime.of(10, 0), LocalTime.of(11, 0), 4,
                DATE, null, active,
                Instant.parse("2026-12-27T10:00:00Z"), Instant.parse("2026-12-27T10:00:00Z"));
    }

    private ClinicHoliday holiday() {
        return new ClinicHoliday(HOLIDAY_ID, CLINIC_ID, DATE.plusDays(1), "Festival",
                Instant.parse("2026-12-27T10:00:00Z"), Instant.parse("2026-12-27T10:00:00Z"));
    }

    private String createBody() {
        return """
                {"doctorId":"%s","dayOfWeek":"MONDAY","windowCode":"MORNING_10_11",
                 "startTime":"10:00","endTime":"11:00","capacity":4,"effectiveFrom":"%s"}
                """.formatted(DOCTOR_ID, DATE);
    }

    @Test
    void createTemplateReturns201WithGenerationCounts() throws Exception {
        when(schedules.createTemplate(eq(CLINIC), eq(DOCTOR_ID), eq(DayOfWeek.MONDAY),
                eq("MORNING_10_11"), eq(LocalTime.of(10, 0)), eq(LocalTime.of(11, 0)),
                eq(4), eq(DATE), isNull(), eq(true)))
                .thenReturn(new TemplateChange(template(true), SUMMARY));

        mvc.perform(post(BASE + "/doctor-schedules")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.template.id").value(TEMPLATE_ID.toString()))
                .andExpect(jsonPath("$.template.dayOfWeek").value("MONDAY"))
                .andExpect(jsonPath("$.template.windowCode").value("MORNING_10_11"))
                .andExpect(jsonPath("$.template.capacity").value(4))
                .andExpect(jsonPath("$.template.active").value(true))
                .andExpect(jsonPath("$.generation.created").value(3))
                .andExpect(jsonPath("$.generation.updated").value(1));
    }

    @Test
    void listAndGetTemplates() throws Exception {
        when(schedules.listTemplates(CLINIC, DOCTOR_ID, true)).thenReturn(List.of(template(true)));
        when(schedules.getTemplate(CLINIC, TEMPLATE_ID)).thenReturn(template(true));

        mvc.perform(get(BASE + "/doctor-schedules")
                        .param("doctorId", DOCTOR_ID.toString())
                        .param("activeOnly", "true")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(TEMPLATE_ID.toString()))
                .andExpect(jsonPath("$[0].effectiveFrom").value(DATE.toString()));
        mvc.perform(get(BASE + "/doctor-schedules/" + TEMPLATE_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doctorId").value(DOCTOR_ID.toString()));
    }

    @Test
    void updateAndDeactivateTemplate() throws Exception {
        when(schedules.updateTemplate(eq(CLINIC), eq(TEMPLATE_ID), eq(DayOfWeek.MONDAY),
                eq("MORNING_10_11"), eq(LocalTime.of(10, 0)), eq(LocalTime.of(11, 0)),
                eq(6), eq(DATE), isNull(), eq(true)))
                .thenReturn(new TemplateChange(template(true), SUMMARY));
        when(schedules.deactivateTemplate(CLINIC, TEMPLATE_ID))
                .thenReturn(new TemplateChange(template(false), SUMMARY));

        mvc.perform(put(BASE + "/doctor-schedules/" + TEMPLATE_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"dayOfWeek":"MONDAY","windowCode":"MORNING_10_11",
                                 "startTime":"10:00","endTime":"11:00","capacity":6,
                                 "effectiveFrom":"%s"}
                                """.formatted(DATE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.generation.created").value(3));
        mvc.perform(delete(BASE + "/doctor-schedules/" + TEMPLATE_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.template.active").value(false));
    }

    @Test
    void holidayCreateListDeleteAndManualGenerationRun() throws Exception {
        when(schedules.createHoliday(CLINIC, DATE.plusDays(1), "Festival"))
                .thenReturn(new HolidayChange(holiday(), SUMMARY));
        when(schedules.listHolidays(CLINIC, DATE, DATE.plusDays(7))).thenReturn(List.of(holiday()));
        when(schedules.deleteHoliday(CLINIC, HOLIDAY_ID))
                .thenReturn(new HolidayChange(holiday(), SUMMARY));
        when(generation.generateClinic(CLINIC)).thenReturn(SUMMARY);

        mvc.perform(post(BASE + "/clinic-holidays")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"holidayDate":"%s","name":"Festival"}
                                """.formatted(DATE.plusDays(1))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.holiday.name").value("Festival"))
                .andExpect(jsonPath("$.generation.created").value(3));
        mvc.perform(get(BASE + "/clinic-holidays")
                        .param("from", DATE.toString())
                        .param("to", DATE.plusDays(7).toString())
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(HOLIDAY_ID.toString()));
        mvc.perform(delete(BASE + "/clinic-holidays/" + HOLIDAY_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.holiday.id").value(HOLIDAY_ID.toString()));
        mvc.perform(post(BASE + "/slot-generation/run")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(3))
                .andExpect(jsonPath("$.failures").value(0));
        verify(generation).generateClinic(CLINIC);
    }

    @Test
    void missingOrWrongApiKeyIs401AndServiceIsNotCalled() throws Exception {
        mvc.perform(post(BASE + "/doctor-schedules")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(get(BASE + "/doctor-schedules")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(schedules, generation);
    }

    @Test
    void unknownClinicIs404() throws Exception {
        UUID unknown = UUID.randomUUID();
        when(clinics.findActiveById(unknown)).thenReturn(Optional.empty());

        mvc.perform(get("/api/admin/clinics/" + unknown + "/doctor-schedules")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
        verifyNoInteractions(schedules, generation);
    }

    @Test
    void doctorOutsideClinicAndUnknownTemplateOrHolidayAre404() throws Exception {
        when(schedules.createTemplate(any(), any(), any(), any(), any(), any(),
                eq(4), any(), any(), eq(true)))
                .thenThrow(new DoctorNotInClinicException("doctor is not an active doctor of clinic"));
        when(schedules.getTemplate(CLINIC, TEMPLATE_ID))
                .thenThrow(new ScheduleTemplateNotFoundException("schedule template not found"));
        when(schedules.deleteHoliday(CLINIC, HOLIDAY_ID))
                .thenThrow(new ClinicHolidayNotFoundException("clinic holiday not found"));

        mvc.perform(post(BASE + "/doctor-schedules")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isNotFound());
        mvc.perform(get(BASE + "/doctor-schedules/" + TEMPLATE_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
        mvc.perform(delete(BASE + "/clinic-holidays/" + HOLIDAY_ID)
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void overlappingTemplateIs400ProblemJson() throws Exception {
        when(schedules.createTemplate(any(), any(), any(), any(), any(), any(),
                eq(4), any(), any(), eq(true)))
                .thenThrow(new IllegalArgumentException("schedule window overlaps active template"));

        mvc.perform(post(BASE + "/doctor-schedules")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("schedule window overlaps active template"));
    }

    @Test
    void invalidRequestsAre400ProblemJson() throws Exception {
        String[] bodies = {
                // capacity 0
                """
                {"doctorId":"%s","dayOfWeek":"MONDAY","windowCode":"X","startTime":"10:00",
                 "endTime":"11:00","capacity":0,"effectiveFrom":"%s"}""".formatted(DOCTOR_ID, DATE),
                // end before start
                """
                {"doctorId":"%s","dayOfWeek":"MONDAY","windowCode":"X","startTime":"11:00",
                 "endTime":"10:00","capacity":4,"effectiveFrom":"%s"}""".formatted(DOCTOR_ID, DATE),
                // effective range reversed
                """
                {"doctorId":"%s","dayOfWeek":"MONDAY","windowCode":"X","startTime":"10:00",
                 "endTime":"11:00","capacity":4,"effectiveFrom":"%s","effectiveTo":"%s"}"""
                        .formatted(DOCTOR_ID, DATE.plusDays(7), DATE),
                // missing doctor
                """
                {"dayOfWeek":"MONDAY","windowCode":"X","startTime":"10:00",
                 "endTime":"11:00","capacity":4,"effectiveFrom":"%s"}""".formatted(DATE),
                // unknown day
                """
                {"doctorId":"%s","dayOfWeek":"FUNDAY","windowCode":"X","startTime":"10:00",
                 "endTime":"11:00","capacity":4,"effectiveFrom":"%s"}""".formatted(DOCTOR_ID, DATE),
                "{not json"};
        for (String body : bodies) {
            mvc.perform(post(BASE + "/doctor-schedules")
                            .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
        // Blank holiday name.
        mvc.perform(post(BASE + "/clinic-holidays")
                        .header(AdminApiKeyInterceptor.API_KEY_HEADER, API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"holidayDate":"%s","name":"  "}
                                """.formatted(DATE)))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(schedules, generation);
    }
}
