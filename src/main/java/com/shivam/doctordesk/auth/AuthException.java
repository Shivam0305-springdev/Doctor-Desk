package com.shivam.doctordesk.auth;

import org.springframework.http.HttpStatus;

/**
 * An auth failure with the HTTP status the API should return. Messages
 * are deliberately generic where they could leak account existence
 * (login, refresh, password reset).
 */
public class AuthException extends RuntimeException {

    private final HttpStatus status;

    public AuthException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    public static AuthException unauthorized(String message) {
        return new AuthException(HttpStatus.UNAUTHORIZED, message);
    }

    public static AuthException forbidden(String message) {
        return new AuthException(HttpStatus.FORBIDDEN, message);
    }

    public static AuthException notFound(String message) {
        return new AuthException(HttpStatus.NOT_FOUND, message);
    }

    public static AuthException conflict(String message) {
        return new AuthException(HttpStatus.CONFLICT, message);
    }

    public static AuthException locked(String message) {
        return new AuthException(HttpStatus.LOCKED, message);
    }

    public static AuthException tooManyRequests(String message) {
        return new AuthException(HttpStatus.TOO_MANY_REQUESTS, message);
    }
}
