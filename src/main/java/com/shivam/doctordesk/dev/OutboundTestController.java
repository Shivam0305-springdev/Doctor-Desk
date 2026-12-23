package com.shivam.doctordesk.dev;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Local-only endpoint for manually sending a WhatsApp test message. Loaded only with the "dev" profile.
 */
@Profile("dev")
@RestController
public class OutboundTestController {

    private final OutboundTestService outboundTestService;

    public OutboundTestController(OutboundTestService outboundTestService) {
        this.outboundTestService = outboundTestService;
    }

    @GetMapping("/send")
    ResponseEntity<String> sendMessage() {
        this.outboundTestService.sendOutboundMessage("hello");
        return ResponseEntity.ok("hello");
    }
}
