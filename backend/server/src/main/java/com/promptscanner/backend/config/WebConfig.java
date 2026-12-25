package com.promptscanner.backend.config;

import com.promptscanner.backend.interceptor.IpRateLimitingInterceptor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@EnableConfigurationProperties(ServerSettings.class)
public class WebConfig implements WebMvcConfigurer {

    private final ServerSettings settings;
    private final IpRateLimitingInterceptor ipRateLimitingInterceptor;

    public WebConfig(ServerSettings settings, IpRateLimitingInterceptor ipRateLimitingInterceptor) {
        this.settings = settings;
        this.ipRateLimitingInterceptor = ipRateLimitingInterceptor;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(settings.cors().allowedOrigins().toArray(String[]::new))
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("*")
                // The API is public and uses no cookies, so credentialed
                // cross-origin requests are never needed.
                .allowCredentials(false);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Every endpoint is rate limited, not just scanning, so cheap reads
        // can't be used to hammer the instance for free.
        registry.addInterceptor(ipRateLimitingInterceptor)
                .addPathPatterns("/api/**");
    }
}
