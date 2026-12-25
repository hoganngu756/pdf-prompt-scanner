package com.promptscanner.backend.config;

import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@Configuration
public class HttpClientConfig {

    /**
     * A bare {@code new RestTemplate()} has no connect or read timeout, so a hung
     * upstream call pins a request thread indefinitely. These bounds keep a slow
     * Gemini response from exhausting the servlet thread pool.
     */
    @Bean
    public RestTemplate restTemplate(RestTemplateBuilder builder) {
        return builder
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ofSeconds(60))
                .build();
    }

    // Deliberately no ObjectMapper bean here: declaring one would replace the
    // mapper Spring Boot configures, for the whole application.
}
