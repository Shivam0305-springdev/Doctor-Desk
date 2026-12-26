package com.shivam.doctordesk.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import com.shivam.doctordesk.common.JsonSupport;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Pilot admin authentication (issue #14): every {@code /api/admin/**} request
 * must carry the shared admin API key in the {@code X-Admin-Api-Key} header.
 *
 * <p>Follows the existing secret-handling pattern of this codebase (the
 * webhook verify token / app secret): the key comes from the environment
 * ({@code ADMIN_API_KEY}), is compared in constant time, and is never logged.
 * When no key is configured the API fails closed — every request is rejected —
 * so an unconfigured deployment never exposes the admin endpoints.
 *
 * <p>This is the pilot trigger channel (curl/Postman for clinic staff). The
 * clinic-portal login with per-user roles and tenant-scoped tokens is issue
 * #33 and will replace this shared key; clinic/doctor scoping is already
 * enforced per request by the controller and service either way.
 */
@Component
public class AdminApiKeyInterceptor implements HandlerInterceptor {

    public static final String API_KEY_HEADER = "X-Admin-Api-Key";

    private static final Logger LOG = LoggerFactory.getLogger(AdminApiKeyInterceptor.class);

    private final JsonSupport json;
    private final String configuredApiKey;

    public AdminApiKeyInterceptor(JsonSupport json,
                                  @Value("${admin.api-key:}") String configuredApiKey) {
        this.json = json;
        this.configuredApiKey = configuredApiKey;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (isAuthorized(request.getHeader(API_KEY_HEADER))) {
            return true;
        }
        LOG.warn("Rejected unauthenticated admin API request {} {}", request.getMethod(), request.getRequestURI());
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(json.toJson(Map.of(
                "type", "about:blank",
                "title", "Unauthorized",
                "status", HttpStatus.UNAUTHORIZED.value(),
                "detail", "A valid " + API_KEY_HEADER + " header is required.",
                "instance", request.getRequestURI())));
        return false;
    }

    private boolean isAuthorized(String suppliedApiKey) {
        if (configuredApiKey == null || configuredApiKey.isBlank()
                || suppliedApiKey == null || suppliedApiKey.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                configuredApiKey.getBytes(StandardCharsets.UTF_8),
                suppliedApiKey.getBytes(StandardCharsets.UTF_8));
    }
}
