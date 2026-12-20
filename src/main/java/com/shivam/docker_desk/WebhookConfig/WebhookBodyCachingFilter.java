package com.shivam.docker_desk.WebhookConfig;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
public class WebhookBodyCachingFilter extends OncePerRequestFilter {
    private final Logger LOG = LoggerFactory.getLogger(WebhookBodyCachingFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {

        // Only cache POST requests to the webhook path to avoid buffering unrelated endpoints
        if ("POST".equalsIgnoreCase(request.getMethod()) && request.getRequestURI().startsWith("/webhook")) {

            LOG.info("Incoming Payload successfully passed the filters and will cached the payload and pass it to Pre-Validation checks.");
            CachedRequestBodyHttpServletRequestBodyFilter wrappedRequest = new CachedRequestBodyHttpServletRequestBodyFilter(request);
            filterChain.doFilter(wrappedRequest, response);
            return;
        }
        filterChain.doFilter(request, response);
    }
}
