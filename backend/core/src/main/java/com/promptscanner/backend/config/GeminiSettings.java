package com.promptscanner.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** @param model configurable because Google retires models on its own schedule */
@ConfigurationProperties("gemini")
public record GeminiSettings(@DefaultValue Api api, @DefaultValue("gemini-3.5-flash-lite") String model) {

    public record Api(@DefaultValue("") String key) {

        public boolean hasKey() {
            return !key.isEmpty() && !key.equals("YOUR_API_KEY_HERE");
        }

        /** Without the key, which a record would otherwise print wherever its settings are logged. */
        @Override
        public String toString() {
            return "Api[key=" + (hasKey() ? "set" : "not set") + "]";
        }
    }
}
