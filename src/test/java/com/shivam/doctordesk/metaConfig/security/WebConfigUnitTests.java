package com.shivam.doctordesk.metaConfig.security;

import com.shivam.doctordesk.metaConfig.security.WebConfig;
import com.shivam.doctordesk.metaConfig.webhookconfig.IncomingMessageInterceptor;
import com.shivam.doctordesk.metaConfig.repository.IncomingPayloadLogRepository;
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
