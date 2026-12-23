package com.shivam.doctordesk.whatsapp.inbound;


import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;


/**
 * Handles webhook callbacks from Meta for the configured WhatsApp Business number.
 *
 * <p>The GET endpoint completes Meta's webhook subscription handshake. The POST endpoint
 * receives callbacks when an end user sends or interacts with a WhatsApp message.</p>
 *
 * <p>Every POST callback is signature-verified and raw-body-cached by the webhook filter and
 * interceptor before this controller is invoked.</p>
 */
@RestController
@RequestMapping("/webhook")
public class WebhookController {

    @Value("${wa.verify-token}")
    private String verifyToken;

    private final WebhookProcessor webhookProcessor;

    public WebhookController(WebhookProcessor webhookProcessor) {
        this.webhookProcessor = webhookProcessor;
    }


    /*
     * Meta invokes this endpoint during webhook setup. It sends the requested challenge,
     * mode, and verify token. The challenge is returned only for a valid subscribe request
     * using the locally configured WA_VERIFY_TOKEN value.
     */
    @GetMapping
    public ResponseEntity<Integer> setupWebHook(
            @RequestParam("hub.mode") String mode,
            @RequestParam("hub.challenge") int challenge,
            @RequestParam("hub.verify_token") String verificationToken
    ) {
        if (mode != null
                && mode.equalsIgnoreCase("subscribe")
                && verificationToken != null
                && verifyToken != null
                && MessageDigest.isEqual(
                        verificationToken.getBytes(StandardCharsets.UTF_8),
                        verifyToken.getBytes(StandardCharsets.UTF_8))) {

            return ResponseEntity.ok(challenge);
        } else {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(null);
        }

    }


    /*
     * Meta invokes this callback whenever an end user sends or interacts with a WhatsApp
     * message. Signature validation happens earlier in the request pipeline. Processing is
     * handed off asynchronously, and a valid callback always receives HTTP 200 so Meta does not
     * repeatedly retry the same event.
     */
    @PostMapping
    public ResponseEntity<Void> receiveCallbackWebhook(@RequestBody byte[] body) {
        webhookProcessor.processAsync(new String(body, StandardCharsets.UTF_8));
        return ResponseEntity.ok().build();
    }
}
