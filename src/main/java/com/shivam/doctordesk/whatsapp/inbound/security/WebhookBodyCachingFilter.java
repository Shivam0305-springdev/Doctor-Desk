package com.shivam.doctordesk.whatsapp.inbound.security;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Caches raw POST bodies for Meta's {@code /webhook} callback endpoint.
 *
 * <p>The cached byte array allows signature verification to use exactly the bytes received
 * from Meta while still allowing the controller and later request components to read the body.</p>
 *
 * <p>Only POST requests whose URI starts with {@code /webhook} are cached. Other application
 * endpoints and HTTP methods pass through without buffering.</p>
 */
@Component
public class WebhookBodyCachingFilter extends OncePerRequestFilter {
    private final Logger LOG = LoggerFactory.getLogger(WebhookBodyCachingFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {

        /*
         * Meta sends end-user message callbacks as signed POST requests. Caching is intentionally
         * restricted to this path to prevent unrelated endpoints from being buffered in memory.
         */
        if ("POST".equalsIgnoreCase(request.getMethod()) && request.getRequestURI().startsWith("/webhook")) {

            try {
                CachedRequestBodyHttpServletRequestBodyFilter wrappedRequest = new CachedRequestBodyHttpServletRequestBodyFilter(request);
                filterChain.doFilter(wrappedRequest, response);
            } catch (IOException e) {
                LOG.warn("Rejected oversized or unreadable webhook payload: {}", e.getMessage());
                response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            }
            return;
        }
        filterChain.doFilter(request, response);
    }
}
