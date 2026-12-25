package com.promptscanner.backend.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Registers the engine's settings for whichever application runs it. */
@Configuration
@EnableConfigurationProperties({ScannerSettings.class, GeminiSettings.class})
class SettingsConfig {
}
