package com.shivam.docker_desk.WebhookConfig;

import com.shivam.docker_desk.entities.IncomingPayloadLog;
import com.shivam.docker_desk.repositories.IncomingPayloadLogRepository;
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
import java.util.Arrays;
import java.util.HexFormat;


@Component
public class IncomingMessageInterceptor implements HandlerInterceptor {

    /**
     * Do not change this value as this is required to validate the payload.
     * This value is sent by meta.
     */
    private static final String SUPPORTED_ENC_KEY = "sha256=";
    private final Logger LOG = LoggerFactory.getLogger(IncomingMessageInterceptor.class);
    private final IncomingPayloadLogRepository incomingPayloadLogRepository;
    @Value("${whatsApp.verification.app_secret}")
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

        // Received a webhook event from meta for message sent by end user.
        IncomingPayloadLog incomingPayloadLog = IncomingPayloadLog.builder()
                .payloadReceivedAt(LocalDateTime.now(Clock.systemUTC()))
                .build();

        // Just an edge case if the request was not cached so there is no need to read it otherwise the controller will get empty request stream.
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
            if (signatureHeader == null || !signatureHeader.startsWith(SUPPORTED_ENC_KEY)) {
                response.sendError(HttpStatus.UNAUTHORIZED.value(), "Missing or invalid X-Hub-Signature-256 header");
                LOG.error("Missing or invalid X-Hub-Signature-256 header");
                incomingPayloadLog.setPayloadVerified(false);
                incomingPayloadLog.setIncomingPayload(rawPayload);
                incomingPayloadLog.setReason("Missing or invalid X-Hub-Signature-256 header");
                return false;
            }




            //setting the raw-payload from cache request in incoming payload entity
            incomingPayloadLog.setIncomingPayload(rawPayload);

            if (!isValidSignature(rawPayload, signatureHeader)) {
                response.sendError(HttpStatus.UNAUTHORIZED.value(), "Invalid webhook signature");
                LOG.error("Unable to Validate the incoming payload. Reason: Invalid webhook signature");

                // if payload verification failed then setting up the reason, verification date and time.
                incomingPayloadLog.setPayloadVerified(false);
                incomingPayloadLog.setPayloadVerifiedAt(LocalDateTime.now(Clock.systemUTC()));
                incomingPayloadLog.setReason("Unable to Validate the incoming payload. Reason: Invalid webhook signature");
                return false;
            }

            LOG.info("Payload verification successful.");

            // if verification passed the setting verified to true.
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

            // persisting the incoming payload and end of validation lifecycle.
            this.incomingPayloadLogRepository.save(incomingPayloadLog);
        }
    }

    private boolean isValidSignature(byte[] rawPayload, String signatureHeader) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec keySpec = new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(keySpec);

            String expectedSignature = SUPPORTED_ENC_KEY + HexFormat.of().formatHex(mac.doFinal(rawPayload));

            return MessageDigest.isEqual(
                    expectedSignature.getBytes(StandardCharsets.UTF_8),
                    signatureHeader.getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            LOG.error("Failed to verify Meta webhook signature");
            throw new IllegalStateException("Failed to verify Meta webhook signature", e);
        }
    }
}
