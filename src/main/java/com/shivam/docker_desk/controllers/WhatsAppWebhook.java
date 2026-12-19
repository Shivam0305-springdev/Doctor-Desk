package com.shivam.docker_desk.controllers;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.shivam.docker_desk.Dto.IncomingMessage;

@RestController
@RequestMapping("/webhook")
public class WhatsAppWebhook {

    @Value("${whatsApp.verification.token}")
    private String verifyToken;


    @GetMapping
    public ResponseEntity<Integer> setupWebHook(
            @RequestParam("hub.mode") String mode,
            @RequestParam("hub.challenge") int challenge,
            @RequestParam("hub.verify_token") String verificationToken
    ) {
        if (mode.equalsIgnoreCase("SUBSCRIBE")
                && verificationToken.equals(this.verifyToken)) {
            System.out.println("MODE: " + mode);
            System.out.println("CHALLENGE: " + challenge);
            System.out.println("VERIFY_TOKEN: " + verificationToken);

            return ResponseEntity.ok(challenge);
        } else {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(null);
        }

    }


    @PostMapping
    public ResponseEntity.BodyBuilder receiveCallbackWebhook(
            @RequestBody IncomingMessage incomingMessage) {

        System.out.println("Received Incoming Message: "+ incomingMessage.toString());
        return ResponseEntity.ok();
    }
}
