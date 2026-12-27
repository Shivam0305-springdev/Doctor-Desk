package com.shivam.doctordesk.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.auth.ClinicRole;
import com.shivam.doctordesk.common.JsonSupport;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Authentication for {@code /api/admin/**}. Two credentials are accepted:
 *
 * <ul>
 *   <li><b>Clinic JWT (issue #33)</b> — the portal path. The Spring
 *       Security resource-server filter has already verified the Bearer
 *       token; here the tenant rule is enforced: the {@code clinicId} in
 *       the path must equal the clinic in the token claims (mismatch is
 *       404, so other clinics are not confirmable), user management
 *       requires ADMIN, and DOCTOR is read-only on the admin API (a
 *       doctor never manages schedules — their own included — through
 *       these endpoints; portal schedule APIs use
 *       {@code ClinicPrincipal.assertCanManageDoctor}).</li>
 *   <li><b>Pilot admin API key (issue #14)</b> — the shared
 *       {@code X-Admin-Api-Key} header from the environment
 *       ({@code ADMIN_API_KEY}), compared in constant time and never
 *       logged. When no key is configured this path fails closed. It
 *       remains the bootstrap/ops channel (e.g. creating the first
 *       clinic ADMIN) and should be retired once every clinic is on
 *       portal logins.</li>
 * </ul>
 */
@Component
public class AdminApiKeyInterceptor implements HandlerInterceptor {

    public static final String API_KEY_HEADER = "X-Admin-Api-Key";

    private static final Logger LOG = LoggerFactory.getLogger(AdminApiKeyInterceptor.class);

    private static final Pattern CLINIC_PATH =
            Pattern.compile("^/api/admin/clinics/([0-9a-fA-F-]{36})(/.*)?$");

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
        Optional<ClinicPrincipal> principal = ClinicPrincipal.current();
        if (principal.isPresent()) {
            return authorizeClinicUser(principal.get(), request, response);
        }
        if (isAuthorized(request.getHeader(API_KEY_HEADER))) {
            return true;
        }
        LOG.warn("Rejected unauthenticated admin API request {} {}", request.getMethod(), request.getRequestURI());
        return reject(response, HttpStatus.UNAUTHORIZED,
                "A valid " + API_KEY_HEADER + " header or clinic login is required.", request);
    }

    private boolean authorizeClinicUser(ClinicPrincipal principal, HttpServletRequest request,
                                        HttpServletResponse response) throws Exception {
        Matcher matcher = CLINIC_PATH.matcher(request.getRequestURI());
        if (matcher.matches()) {
            UUID pathClinicId;
            try {
                pathClinicId = UUID.fromString(matcher.group(1));
            } catch (IllegalArgumentException e) {
                return reject(response, HttpStatus.NOT_FOUND, "Clinic not found.", request);
            }
            if (!principal.clinicId().equals(pathClinicId)) {
                // Tenant isolation: never confirm another clinic exists.
                LOG.warn("Rejected cross-clinic admin API request {} {} for user {}",
                        request.getMethod(), request.getRequestURI(), principal.userId());
                return reject(response, HttpStatus.NOT_FOUND, "Clinic not found.", request);
            }
            String rest = matcher.group(2) == null ? "" : matcher.group(2);
            if (rest.startsWith("/users") && principal.role() != ClinicRole.ADMIN) {
                return reject(response, HttpStatus.FORBIDDEN,
                        "Only clinic ADMIN users can manage clinic users.", request);
            }
        }
        if (principal.role() == ClinicRole.DOCTOR
                && !"GET".equalsIgnoreCase(request.getMethod())) {
            return reject(response, HttpStatus.FORBIDDEN,
                    "Doctors have read-only access to the admin API.", request);
        }
        return true;
    }

    private boolean reject(HttpServletResponse response, HttpStatus status, String detail,
                           HttpServletRequest request) throws Exception {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(json.toJson(Map.of(
                "type", "about:blank",
                "title", status.getReasonPhrase(),
                "status", status.value(),
                "detail", detail,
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
