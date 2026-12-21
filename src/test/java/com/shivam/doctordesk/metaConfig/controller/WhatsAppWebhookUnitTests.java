package com.shivam.doctordesk.metaConfig.controller;

import com.shivam.doctordesk.metaConfig.controller.WhatsAppWebhook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WhatsAppWebhookUnitTests {

    private WhatsAppWebhook webhook;

    @BeforeEach
    void setUp() {
        webhook = new WhatsAppWebhook();
        ReflectionTestUtils.setField(webhook, "verifyToken", "test-token");
    }

    @Test
    void returnsChallengeForValidSubscription() {
        ResponseEntity<Integer> response = webhook.setupWebHook("subscribe", 12345, "test-token");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(12345, response.getBody());
    }

    @Test
    void rejectsWrongVerifyToken() {
        ResponseEntity<Integer> response = webhook.setupWebHook("subscribe", 12345, "wrong-token");
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void rejectsWrongMode() {
        ResponseEntity<Integer> response = webhook.setupWebHook("unsubscribe", 12345, "test-token");
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void handlesNullSubscriptionInputs() {
        assertEquals(HttpStatus.FORBIDDEN, webhook.setupWebHook(null, 12345, "test-token").getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, webhook.setupWebHook("subscribe", 12345, null).getStatusCode());
    }

    @Test
    void rejectsWhenConfiguredVerifyTokenIsNull() {
        ReflectionTestUtils.setField(webhook, "verifyToken", null);
        assertEquals(HttpStatus.FORBIDDEN,
                webhook.setupWebHook("subscribe", 12345, "test-token").getStatusCode());
    }

    @Test
    void returnsOkForMetaCallback() {
        ResponseEntity<Void> response = webhook.receiveCallbackWebhook();
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }
}
