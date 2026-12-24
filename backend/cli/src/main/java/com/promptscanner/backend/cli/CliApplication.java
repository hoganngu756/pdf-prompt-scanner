package com.promptscanner.backend.cli;

import com.promptscanner.backend.service.ScanOrchestrationService;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.PrintStream;
import java.util.List;

/**
 * The command-line tool: the scanning engine from core, without a web server.
 *
 * Scans the engine's packages as well as its own, since core has no
 * application class of its own.
 */
@SpringBootApplication(scanBasePackages = "com.promptscanner.backend")
public class CliApplication {

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        ScanCommand.Options options;
        try {
            options = ScanCommand.Options.parse(List.of(args));
        } catch (IllegalArgumentException e) {
            err.println("promptscanner: " + e.getMessage());
            err.println("Run promptscanner --help for usage.");
            return ScanCommand.EXIT_USAGE;
        }
        if (options.help()) {
            out.print(ScanCommand.USAGE);
            return ScanCommand.EXIT_CLEAN;
        }
        boolean colour = out == System.out && System.console() != null && System.getenv("NO_COLOR") == null;
        Report report = options.json() ? new JsonReport(out) : new TextReport(out, colour);
        String[] settings = options.timeLimit() == null ? new String[0]
                : new String[] {"--app.scan.time-limit=" + options.timeLimit().toSeconds() + "s"};
        try (ConfigurableApplicationContext context = start(options.verbose(), settings)) {
            return new ScanCommand(context.getBean(ScanOrchestrationService.class), report, err)
                    .run(options);
        }
    }

    /**
     * The user's arguments are never handed to Spring: a file named
     * {@code --gemini.api.key=...} must be scanned, not read as a setting. Only
     * settings built here from parsed options are.
     */
    static ConfigurableApplicationContext start(boolean verbose, String... settings) {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(CliApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false);
        if (verbose) {
            builder.properties("logging.level.com.promptscanner=INFO", "logging.level.org.apache.pdfbox=WARN",
                    "logging.level.org.apache.fontbox=WARN");
        }
        return builder.run(settings);
    }
}
