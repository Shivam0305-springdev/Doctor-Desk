package com.shivam.doctordesk.metaConfig.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.shivam.doctordesk.metaConfig.webhookconfig.IncomingMessageInterceptor;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final IncomingMessageInterceptor incomingMessageInterceptor;

    public WebConfig(IncomingMessageInterceptor incomingMessageInterceptor) {
        this.incomingMessageInterceptor = incomingMessageInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry
                .addInterceptor(incomingMessageInterceptor)
                .addPathPatterns("/webhook")
                .excludeHttpMethods(HttpMethod.GET);
    }
}
