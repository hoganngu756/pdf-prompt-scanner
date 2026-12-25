package com.promptscanner.backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ServerSettingsTest {

    @EnableConfigurationProperties(ServerSettings.class)
    static class Config {}

    private final ApplicationContextRunner app = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void readsTheDocumentedEnvironmentVariables() {
        app.withPropertyValues("app.cors.allowed-origins=https://a.example, https://b.example")
                .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                                "APP_SCAN_MAXCONCURRENT", "3", "APP_SCAN_MAXWAIT", "5s", "APP_SCAN_RATELIMITRPM", "99"))))
                .run(context -> {
                    ServerSettings settings = context.getBean(ServerSettings.class);
                    assertEquals(new ServerSettings.Scan(3, 10, Duration.ofSeconds(5), 99, 1), settings.scan());
                    assertEquals(120, settings.api().rateLimitRpm());
                    assertEquals(0, settings.ai().perClientDailyLimit());
                    assertEquals(List.of("https://a.example", "https://b.example"), settings.cors().allowedOrigins());
                });
    }

    @Test
    void noOriginsMeansNoneRatherThanAll() {
        app.withPropertyValues("app.cors.allowed-origins=").run(context ->
                assertEquals(List.of(), context.getBean(ServerSettings.class).cors().allowedOrigins()));
    }

    @Test
    void refusesToStartOnSettingsThatCannotWork() {
        String origins = "app.cors.allowed-origins=https://a.example";
        app.run(context -> assertNotNull(context.getStartupFailure(), "origins left out"));
        app.withPropertyValues(origins, "app.scan.max-concurrent=0")
                .run(context -> assertNotNull(context.getStartupFailure()));
        app.withPropertyValues(origins, "app.scan.max-waiting=-1")
                .run(context -> assertNotNull(context.getStartupFailure()));
    }
}
