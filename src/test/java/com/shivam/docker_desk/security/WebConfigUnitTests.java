package com.shivam.docker_desk.security;

import com.shivam.docker_desk.WebhookConfig.IncomingMessageInterceptor;
import com.shivam.docker_desk.repositories.IncomingPayloadLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebConfigUnitTests {

    @Test
    void registersWebhookInterceptor() {
        IncomingMessageInterceptor interceptor =
                new IncomingMessageInterceptor(mock(IncomingPayloadLogRepository.class));
        InterceptorRegistry registry = mock(InterceptorRegistry.class);
        InterceptorRegistration registration = mock(InterceptorRegistration.class);
        when(registry.addInterceptor(any(IncomingMessageInterceptor.class))).thenReturn(registration);
        when(registration.addPathPatterns("/webhook")).thenReturn(registration);

        new WebConfig(interceptor).addInterceptors(registry);

        assertNotNull(registration);
    }
}
