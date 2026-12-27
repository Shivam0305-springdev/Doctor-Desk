package com.shivam.doctordesk.portal;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.shivam.doctordesk.auth.AuthException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * RFC 9457 {@code application/problem+json} errors for the portal
 * appointment API (issue #34), same shape as the auth/admin handlers.
 * Scoped to the portal package.
 *
 * <ul>
 *   <li>400 — invalid body/query (bad phone, unclaimable source,
 *       non-staff status target, malformed ids/dates)</li>
 *   <li>403 — role denial (a doctor touching another doctor's day)</li>
 *   <li>404 — appointment/doctor/window id not in the caller's clinic</li>
 *   <li>409 — invalid status transition, full/unavailable window,
 *       same-day duplicate booking</li>
 * </ul>
 */
@RestControllerAdvice(basePackages = "com.shivam.doctordesk.portal")
public class PortalApiExceptionHandler {

    @ExceptionHandler(PortalException.class)
    ProblemDetail portal(PortalException ex, HttpServletRequest request) {
        return problem(ex.status(), ex.getMessage(), request);
    }

    /** Tenant/role guards from {@code ClinicPrincipal} (issue #33). */
    @ExceptionHandler(AuthException.class)
    ProblemDetail auth(AuthException ex, HttpServletRequest request) {
        return problem(ex.status(), ex.getMessage(), request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail accessDenied(AccessDeniedException ex, HttpServletRequest request) {
        return problem(HttpStatus.FORBIDDEN,
                "Your role cannot perform this action.", request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException ex, HttpServletRequest request) {
        return problem(HttpStatus.BAD_REQUEST, ex.getMessage(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ProblemDetail validationFailed(MethodArgumentNotValidException ex,
                                   HttpServletRequest request) {
        ProblemDetail detail = problem(HttpStatus.BAD_REQUEST,
                "Request validation failed.", request);
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> Map.of(
                        "field", error.getField(),
                        "message", String.valueOf(error.getDefaultMessage())))
                .toList();
        detail.setProperty("errors", errors);
        return detail;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class})
    ProblemDetail unreadable(Exception ex, HttpServletRequest request) {
        return problem(HttpStatus.BAD_REQUEST,
                "Request body or parameters are malformed.", request);
    }

    private static ProblemDetail problem(HttpStatus status, String detail,
                                         HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        problem.setInstance(java.net.URI.create(request.getRequestURI()));
        return problem;
    }
}
