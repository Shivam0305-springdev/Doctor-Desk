package com.shivam.doctordesk.dev;

import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Profile("dev")
@Configuration
public class RestClientConfig {

        @Bean
        public RestClient.Builder restClientBuilder() {
            return RestClient.builder();
        }
}
