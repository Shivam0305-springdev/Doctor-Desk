package com.shivam.doctordesk.whatsapp.inbound.security;

import com.shivam.doctordesk.whatsapp.inbound.audit.IncomingPayloadLog;
import com.shivam.doctordesk.whatsapp.inbound.audit.IncomingPayloadLogRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.transaction.Transactional;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.regex.Pattern;


/**
 * Verifies Meta WhatsApp webhook callbacks before the POST controller executes.
 *
 * <p>Meta computes an HMAC-SHA256 signature from the exact raw request body and places it in
 * {@code X-Hub-Signature-256}. The interceptor reproduces that signature with WA_APP_SECRET,
 * compares the values in constant time, and rejects missing or malformed signatures.</p>
 *
 * <p>Accepted and rejected payload attempts are recorded in {@code IncomingPayloadLog} for
 * security auditing. The raw body remains available to downstream processing only after the
 * signature is successfully verified.</p>
 */
@Component
public class IncomingMessageInterceptor implements HandlerInterceptor {

    /**
     * Do not change this value as this is required to validate the payload.
     * This value is sent by meta.
     */
    private static final String SUPPORTED_ENC_KEY = "sha256=";
    private static final Pattern SIGNATURE_PATTERN = Pattern.compile("^sha256=[0-9a-fA-F]{64}$");
    /*
     * Meta signs each callback with the app secret. Verification must use the exact cached bytes,
     * not a reserialized or decoded JSON representation, because whitespace changes the signature.
     */
    private final Logger LOG = LoggerFactory.getLogger(IncomingMessageInterceptor.class);
    private final IncomingPayloadLogRepository incomingPayloadLogRepository;
    @Value("${wa.app-secret}")
    private String appSecret;

    public IncomingMessageInterceptor(IncomingPayloadLogRepository incomingPayloadLogRepository) {
        this.incomingPayloadLogRepository = incomingPayloadLogRepository;
    }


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
    @Transactional
    @Override
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) throws Exception {

        /*
         * Create an audit record immediately because every callback, including malformed or
         * unsigned requests, may represent a security-relevant event. Payload timing is UTC.
         */
        IncomingPayloadLog incomingPayloadLog = IncomingPayloadLog.builder()
                .payloadReceivedAt(LocalDateTime.now(Clock.systemUTC()))
                .build();

        /*
         * The body cache filter must wrap the request before this interceptor runs. If the filter
         * is missing or misconfigured, rejecting the request prevents an empty or reread body from
         * reaching the controller and avoids an inaccurate signature result.
         */
        if (!(request instanceof CachedRequestBodyHttpServletRequestBodyFilter cached)) {
            LOG.error("Request is not cached, filter not applied");
            incomingPayloadLog.setPayloadVerified(false);
            incomingPayloadLog.setReason("Payload was not cached.");
            response.setStatus(HttpStatus.INTERNAL_SERVER_ERROR.value());
            return false;
        }
        try {
            LOG.info("Payload enters into verification state");

            byte[] rawPayload = cached.getCachedBody();
            String signatureHeader = request.getHeader("X-Hub-Signature-256");
            if (signatureHeader == null || !SIGNATURE_PATTERN.matcher(signatureHeader).matches()) {
                response.sendError(HttpStatus.FORBIDDEN.value(), "Missing or invalid X-Hub-Signature-256 header");
                LOG.error("Missing or invalid X-Hub-Signature-256 header");
                incomingPayloadLog.setPayloadVerified(false);
                incomingPayloadLog.setIncomingPayload(rawPayload);
                incomingPayloadLog.setPayloadVerifiedAt(LocalDateTime.now(Clock.systemUTC()));
                incomingPayloadLog.setReason("Missing or invalid X-Hub-Signature-256 header");
                return false;
            }




            /* Store the exact raw callback bytes in the audit entity before signature processing.
             * This allows operators to investigate rejected payloads without rerunning Meta traffic.
             */
            incomingPayloadLog.setIncomingPayload(rawPayload);

            if (!isValidSignature(rawPayload, signatureHeader)) {
                response.sendError(HttpStatus.FORBIDDEN.value(), "Invalid webhook signature");
                LOG.error("Unable to Validate the incoming payload. Reason: Invalid webhook signature");

                /* Record verification failure details and timestamp for security monitoring.
                 * Do not log the supplied signature or application secret.
                 */
                incomingPayloadLog.setPayloadVerified(false);
                incomingPayloadLog.setPayloadVerifiedAt(LocalDateTime.now(Clock.systemUTC()));
                incomingPayloadLog.setReason("Unable to Validate the incoming payload. Reason: Invalid webhook signature");
                return false;
            }

            LOG.info("Payload verification successful.");

            /* Verification passed; mark the audit record before allowing the POST controller
             * to process the end-user WhatsApp event.
             */
            incomingPayloadLog.setPayloadVerified(true);
            incomingPayloadLog.setPayloadVerifiedAt(LocalDateTime.now(Clock.systemUTC()));
            return true;
        } catch (Exception e) {
            LOG.error("Something went wrong while payload verification. Exception: {}", e.getMessage());
            incomingPayloadLog.setPayloadVerified(false);
            incomingPayloadLog.setReason("Verification error. got exception." + e.getMessage());
            response.sendError(HttpStatus.INTERNAL_SERVER_ERROR.value());
            return false;
        } finally {

            // Persist the incoming payload and end the validation lifecycle.
            try {
                this.incomingPayloadLogRepository.save(incomingPayloadLog);
            } catch (Exception persistenceException) {
                LOG.error("Unable to persist webhook verification result", persistenceException);
            }
        }
    }

    private boolean isValidSignature(byte[] rawPayload, String signatureHeader) throws Exception {
        if (appSecret == null || appSecret.isBlank()) {
            LOG.error("Webhook app secret is not configured");
            return false;
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        SecretKeySpec keySpec = new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        mac.init(keySpec);

        String expectedSignature = SUPPORTED_ENC_KEY + HexFormat.of().formatHex(mac.doFinal(rawPayload));

        return MessageDigest.isEqual(
                expectedSignature.getBytes(StandardCharsets.UTF_8),
                signatureHeader.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8)
        );
    }
}
