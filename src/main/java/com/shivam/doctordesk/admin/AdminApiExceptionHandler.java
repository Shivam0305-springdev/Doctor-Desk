package com.shivam.doctordesk.admin;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.shivam.doctordesk.auth.AuthException;
import com.shivam.doctordesk.booking.ClinicHolidayNotFoundException;
import com.shivam.doctordesk.booking.DoctorNotInClinicException;
import com.shivam.doctordesk.booking.ScheduleTemplateNotFoundException;
import com.shivam.doctordesk.booking.UnavailabilityNotFoundException;
import com.shivam.doctordesk.handoff.HandoffSessionNotFoundException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Standard errors for the admin API (issue #14): RFC 9457
 * {@code application/problem+json} via Spring's {@link ProblemDetail}, the
 * same shape the auth interceptor returns for 401. Scoped to the admin
 * package so webhook behaviour is untouched.
 *
 * <ul>
 *   <li>400 — invalid request body, date/time range, or malformed JSON/ids</li>
 *   <li>404 — unknown/inactive clinic, doctor not in the clinic, or an
 *       unavailability/schedule-template/holiday/handoff-session id that
 *       does not exist in the clinic</li>
 *   <li>409 — the unavailability is in a state that forbids the action
 *       (previewing a confirmed record, confirming a closed one)</li>
 * </ul>
 */
@RestControllerAdvice(basePackages = "com.shivam.doctordesk.admin")
public class AdminApiExceptionHandler {

    @ExceptionHandler({ClinicNotFoundException.class, DoctorNotInClinicException.class,
            UnavailabilityNotFoundException.class, ScheduleTemplateNotFoundException.class,
            ClinicHolidayNotFoundException.class,
            HandoffNotFoundException.class, HandoffSessionNotFoundException.class})
    ProblemDetail notFound(IllegalArgumentException ex, HttpServletRequest request) {
        return problem(HttpStatus.NOT_FOUND, ex.getMessage(), request);
    }

    /** Clinic-auth failures from the user-seed endpoint (issue #33). */
    @ExceptionHandler(AuthException.class)
    ProblemDetail auth(AuthException ex, HttpServletRequest request) {
        return problem(ex.status(), ex.getMessage(), request);
    }

    @ExceptionHandler(IllegalStateException.class)
    ProblemDetail conflict(IllegalStateException ex, HttpServletRequest request) {
        return problem(HttpStatus.CONFLICT, ex.getMessage(), request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException ex, HttpServletRequest request) {
        return problem(HttpStatus.BAD_REQUEST, ex.getMessage(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ProblemDetail validationFailed(MethodArgumentNotValidException ex, HttpServletRequest request) {
        ProblemDetail detail = problem(HttpStatus.BAD_REQUEST, "Request validation failed.", request);
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> Map.of(
                        "field", error.getField(),
                        "message", String.valueOf(error.getDefaultMessage())))
                .toList();
        detail.setProperty("errors", errors);
        return detail;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ProblemDetail unreadable(Exception ex, HttpServletRequest request) {
        return problem(HttpStatus.BAD_REQUEST, "Request body or path parameters are malformed.", request);
    }

    private static ProblemDetail problem(HttpStatus status, String detail, HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        problem.setInstance(java.net.URI.create(request.getRequestURI()));
        return problem;
    }
}
