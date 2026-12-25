package com.promptscanner.backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SettingsTest {

    private final ApplicationContextRunner app = new ApplicationContextRunner()
            .withUserConfiguration(SettingsConfig.class);

    @Test
    void theServersLimitsAreTheDefaults() {
        app.run(context -> {
            ScannerSettings settings = context.getBean(ScannerSettings.class);
            assertEquals(new ScannerSettings.Scan(Duration.ofSeconds(60), true, 50, Duration.ofSeconds(15),
                    Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(20), true), settings.scan());
            assertEquals(new ScannerSettings.Ocr(Duration.ofSeconds(20), 400), settings.ocr());
            assertEquals(new ScannerSettings.InvisibleText(Duration.ofSeconds(30), 10, 300), settings.invisibleText());
            assertEquals(new ScannerSettings.CoveredText(Duration.ofSeconds(15), 10), settings.coveredText());
            assertEquals(new ScannerSettings.Ai(0, 4), settings.ai());
            assertEquals("gemini-3.5-flash-lite", context.getBean(GeminiSettings.class).model());
            assertFalse(context.getBean(GeminiSettings.class).api().hasKey());
        });
    }

    @Test
    void settingsCanComeFromTheEnvironmentInEitherSpelling() {
        app.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("test-systemEnvironment",
                        Map.of("APP_SCAN_MAXPAGES", "7", "APP_INVISIBLE_TEXT_MAX_PAGES", "8"))))
                .run(context -> {
                    ScannerSettings settings = context.getBean(ScannerSettings.class);
                    assertEquals(7, settings.scan().maxPages());
                    assertEquals(8, settings.invisibleText().maxPages());
                });
    }

    @Test
    void theKeyIsNeverPrinted() {
        app.withPropertyValues("gemini.api.key=secret-value").run(context -> {
            GeminiSettings settings = context.getBean(GeminiSettings.class);
            assertEquals("secret-value", settings.api().key());
            assertFalse(settings.toString().contains("secret-value"), settings.toString());
        });
    }

    @Test
    void refusesToStartWithNoAiCallsAllowedAtOnce() {
        app.withPropertyValues("app.ai.max-concurrent=0").run(context -> {
            assertNotNull(context.getStartupFailure());
            Throwable cause = context.getStartupFailure();
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertEquals("app.ai.max-concurrent must be at least 1", cause.getMessage());
        });
    }
}
