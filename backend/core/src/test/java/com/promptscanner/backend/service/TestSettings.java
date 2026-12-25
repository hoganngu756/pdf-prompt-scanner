package com.promptscanner.backend.service;

import com.promptscanner.backend.config.ScannerSettings;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.convert.ApplicationConversionService;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Settings bound as Spring binds them, so tests use the real names and defaults. */
final class TestSettings {

    /** Ample for a test document. */
    static final Duration ENOUGH = Duration.ofSeconds(15);

    private TestSettings() {}

    /** @param changed settings that differ from the defaults, as {@code name=value} */
    static ScannerSettings with(String... changed) {
        Map<String, String> values = new HashMap<>();
        for (String setting : changed) {
            String[] parts = setting.split("=", 2);
            values.put(parts[0], parts[1]);
        }
        return new Binder(java.util.List.of(new MapConfigurationPropertySource(values)), null,
                ApplicationConversionService.getSharedInstance())
                .bindOrCreate("app", ScannerSettings.class);
    }
}
