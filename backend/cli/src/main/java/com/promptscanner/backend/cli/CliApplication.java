package com.promptscanner.backend.cli;

import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The command-line tool: the scanning engine from core, without a web server.
 *
 * Scans the engine's packages as well as its own, since core has no
 * application class of its own.
 */
@SpringBootApplication(scanBasePackages = "com.promptscanner.backend")
public class CliApplication {

    public static void main(String[] args) {
        try (ConfigurableApplicationContext context = start(args)) {
            // The scan command comes in the next step of the migration
            System.err.println("promptscanner: no commands yet");
        }
        System.exit(64);
    }

    static ConfigurableApplicationContext start(String... args) {
        return new SpringApplicationBuilder(CliApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .run(args);
    }
}
