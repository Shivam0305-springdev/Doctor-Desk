package com.shivam.doctordesk.outbound.controller;

import com.shivam.doctordesk.outbound.service.SendOutboundMessages;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SendMessage {

    private final SendOutboundMessages sendOutboundMessages;

    public SendMessage(SendOutboundMessages sendOutboundMessages) {
        this.sendOutboundMessages = sendOutboundMessages;
    }

    @GetMapping("/send")
    ResponseEntity<String> sendMessage() {
        this.sendOutboundMessages.sendOutboundMessage("hello");
        return ResponseEntity.ok("hello");
    }
}
