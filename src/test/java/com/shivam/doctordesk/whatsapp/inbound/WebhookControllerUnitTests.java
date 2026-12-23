package com.shivam.doctordesk.whatsapp.inbound;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class WebhookControllerUnitTests {

    private WebhookController webhook;
    private WebhookProcessor processor;

    @BeforeEach
    void setUp() {
        processor = mock(WebhookProcessor.class);
        webhook = new WebhookController(processor);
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
    void returnsOkAndForwardsMetaCallbackToProcessor() {
        String body = "{\"object\":\"whatsapp_business_account\"}";
        ResponseEntity<Void> response = webhook.receiveCallbackWebhook(body.getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(processor).processAsync(body);
    }
}
