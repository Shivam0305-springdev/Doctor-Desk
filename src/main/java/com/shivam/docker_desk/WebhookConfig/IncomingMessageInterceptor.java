package com.shivam.docker_desk.WebhookConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;


@Component
public class IncomingMessageInterceptor implements HandlerInterceptor {

    /**
     * Do not change this value as this is required to validate the payload.
     * This value is sent by meta.
     */
    private static final String SUPPORTED_ENC_KEY = "sha256=";

    @Value("${whatsApp.verification.app_secret}")
    private String appSecret;


    /**
     * This will intercept all incoming messages from meta to POST webhook method.
     * <p>Functionality:</p>
     * This interceptor will intercept the incoming message, fetch the header X-Hub-Signature-256
     * then perform payload validation
     * <p>To validate the payload:</p>
     * <p>1. Generate a SHA256 signature using the payload and your app's App Secret.</p>
     * <p>
     * 2. Compare your signature to the signature in the X-Hub-Signature-256 header (everything after sha256=). If the signatures match, the payload is genuine.
     *
     * @param request  current HTTP request
     * @param response current HTTP response
     * @param handler  chosen handler to execute, for type and/or instance evaluation
     * @return true if payload verifies else trigger an alert that invalid payload received
     * @throws Exception and store necessary details to monitor the payload for security.
     */
    @Override
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) throws Exception {
        String signatureHeader = request.getHeader("X-Hub-Signature-256");
        if (signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            response.sendError(HttpStatus.UNAUTHORIZED.value(), "Missing or invalid X-Hub-Signature-256 header");
            return false;
        }

        byte[] rawPayload = (request instanceof CachedRequestBodyHttpServletRequestBodyFilter cachedRequest)
                ? cachedRequest.getCachedBody()
                : request.getInputStream().readAllBytes();

        if (!isValidSignature(rawPayload, signatureHeader)) {
            response.sendError(HttpStatus.UNAUTHORIZED.value(), "Invalid webhook signature");
            return false;
        }


        return true;
    }

    private boolean isValidSignature(byte[] rawPayload, String signatureHeader) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec keySpec = new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(keySpec);

            String expectedSignature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(rawPayload));

            return MessageDigest.isEqual(
                    expectedSignature.getBytes(StandardCharsets.UTF_8),
                    signatureHeader.getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            throw new IllegalStateException("Failed to verify Meta webhook signature", e);
        }
    }
}
