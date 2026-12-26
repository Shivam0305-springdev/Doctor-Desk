package com.shivam.doctordesk.config;

import com.shivam.doctordesk.admin.AdminApiKeyInterceptor;
import com.shivam.doctordesk.whatsapp.inbound.security.IncomingMessageInterceptor;
import com.shivam.doctordesk.whatsapp.inbound.audit.IncomingPayloadLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebConfigUnitTests {

    @Test
    void registersWebhookAndAdminInterceptors() {
        IncomingMessageInterceptor interceptor =
                new IncomingMessageInterceptor(mock(IncomingPayloadLogRepository.class));
        AdminApiKeyInterceptor adminInterceptor = mock(AdminApiKeyInterceptor.class);
        InterceptorRegistry registry = mock(InterceptorRegistry.class);
        InterceptorRegistration registration = mock(InterceptorRegistration.class);
        when(registry.addInterceptor(any())).thenReturn(registration);
        when(registration.addPathPatterns(any(String[].class))).thenReturn(registration);
        when(registration.excludeHttpMethods(any(org.springframework.http.HttpMethod[].class))).thenReturn(registration);

        new WebConfig(interceptor, adminInterceptor).addInterceptors(registry);

        assertNotNull(registration);
        org.mockito.Mockito.verify(registry).addInterceptor(interceptor);
        org.mockito.Mockito.verify(registry).addInterceptor(adminInterceptor);
        org.mockito.Mockito.verify(registration).addPathPatterns("/webhook");
        org.mockito.Mockito.verify(registration).addPathPatterns("/api/admin/**");
    }
}
