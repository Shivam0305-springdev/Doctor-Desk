package com.shivam.doctordesk.portal;

import org.springframework.http.HttpStatus;

/**
 * A portal appointment failure with the HTTP status the API should
 * return (issue #34), rendered as RFC 9457 problem+json by
 * {@link PortalApiExceptionHandler}: 400 for a malformed request, 404
 * for an id that does not exist in the caller's clinic, 409 for a
 * state conflict (invalid transition, full window, duplicate booking).
 * Role denial (403) and cross-clinic guards come from
 * {@code ClinicPrincipal} as {@code AuthException}.
 */
public class PortalException extends RuntimeException {

    private final HttpStatus status;

    public PortalException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    public static PortalException badRequest(String message) {
        return new PortalException(HttpStatus.BAD_REQUEST, message);
    }

    public static PortalException notFound(String message) {
        return new PortalException(HttpStatus.NOT_FOUND, message);
    }

    public static PortalException conflict(String message) {
        return new PortalException(HttpStatus.CONFLICT, message);
    }
}
