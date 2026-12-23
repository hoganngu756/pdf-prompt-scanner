package com.promptscanner.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;

class SecretsNotPackagedTest {

    @Test
    void theGeminiKeyFileIsNotOnTheClasspath() {
        // Regression: a local build copied the gitignored key file into the jar,
        // so anyone given the jar could read the key. What is on the classpath
        // here is what the build packages.
        assertNull(getClass().getResource("/application-secrets.properties"),
                "application-secrets.properties must be excluded from the build's resources (pom.xml)");
    }
}
