package com.shivam.doctordesk.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.shivam.doctordesk.admin.AdminApiKeyInterceptor;
import com.shivam.doctordesk.whatsapp.inbound.security.IncomingMessageInterceptor;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final IncomingMessageInterceptor incomingMessageInterceptor;
    private final AdminApiKeyInterceptor adminApiKeyInterceptor;

    public WebConfig(IncomingMessageInterceptor incomingMessageInterceptor,
                     AdminApiKeyInterceptor adminApiKeyInterceptor) {
        this.incomingMessageInterceptor = incomingMessageInterceptor;
        this.adminApiKeyInterceptor = adminApiKeyInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry
                .addInterceptor(incomingMessageInterceptor)
                .addPathPatterns("/webhook")
                .excludeHttpMethods(HttpMethod.GET);
        registry
                .addInterceptor(adminApiKeyInterceptor)
                .addPathPatterns("/api/admin/**");
    }
}
