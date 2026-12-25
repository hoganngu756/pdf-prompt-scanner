package com.promptscanner.backend.cli;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.dto.Verdict;
import com.promptscanner.backend.service.ScanOrchestrationService;
import com.promptscanner.backend.service.UnscannableFileException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Scans each file named on the command line and prints what it found. */
final class ScanCommand {

    static final int EXIT_CLEAN = 0;
    static final int EXIT_INJECTION = 1;
    static final int EXIT_INCONCLUSIVE = 2;
    static final int EXIT_ERROR = 3;
    /** As in sysexits.h. */
    static final int EXIT_USAGE = 64;

    static final String USAGE = """
            Usage: promptscanner [options] <file.pdf>...

            Scans PDFs for prompt injection: hidden text, suspicious document
            structure, and instructions aimed at an AI.

            Options:
              --ai          Also ask Gemini to read the text. Needs GEMINI_API_KEY,
                            and sends the document's text to Google.
              --no-rules    Skip the heuristic rules.
              --json        Print the results as a JSON array, one entry per file:
                            the web API's response with the file name added.
              --time-limit SECONDS
                            How long one file's scan may take. Default 300; 0 for
                            no limit. A file that needs longer is reported as
                            inconclusive, with what was not examined.
              -v, --verbose Log what the scanner is doing.
              -h, --help    Show this help.
              --version     Show the version.
              --            Treat everything after this as a file name.

            Exit status, for the worst result across all files:
              1  injection detected
              3  a file could not be scanned
              2  inconclusive: part of a file or a check was not examined
              0  every file is clean
              64 the command was used wrongly
            """;

    /**
     * @param timeLimit null for the default in application.properties
     */
    record Options(List<Path> files, boolean ai, boolean rules, boolean json, Duration timeLimit,
                   boolean verbose, boolean help, boolean version) {

        /** A week: far beyond any real document, and safely inside Duration's range. */
        static final long MAX_TIME_LIMIT_SECONDS = 7 * 24 * 60 * 60;

        static Options parse(List<String> args) {
            List<Path> files = new ArrayList<>();
            boolean ai = false;
            boolean rules = true;
            boolean json = false;
            Duration timeLimit = null;
            boolean verbose = false;
            boolean help = false;
            boolean version = false;
            boolean optionsEnded = false;
            for (int i = 0; i < args.size(); i++) {
                String arg = args.get(i);
                if (optionsEnded || !arg.startsWith("-") || arg.equals("-")) {
                    files.add(Path.of(arg));
                    continue;
                }
                if (arg.startsWith("--time-limit=")) {
                    timeLimit = seconds(arg.substring("--time-limit=".length()));
                    continue;
                }
                switch (arg) {
                    case "--" -> optionsEnded = true;
                    case "--ai" -> ai = true;
                    case "--no-rules" -> rules = false;
                    case "--json" -> json = true;
                    case "--time-limit" -> {
                        if (++i == args.size()) {
                            throw new IllegalArgumentException("--time-limit needs a number of seconds.");
                        }
                        timeLimit = seconds(args.get(i));
                    }
                    case "-v", "--verbose" -> verbose = true;
                    case "-h", "--help" -> help = true;
                    case "--version" -> version = true;
                    default -> throw new IllegalArgumentException("Unknown option: " + Terminal.safe(arg));
                }
            }
            if (!help && !version && files.isEmpty()) {
                throw new IllegalArgumentException("No files given.");
            }
            return new Options(List.copyOf(files), ai, rules, json, timeLimit, verbose, help, version);
        }

        private static Duration seconds(String value) {
            long seconds;
            try {
                seconds = Long.parseLong(value);
            } catch (NumberFormatException e) {
                seconds = -1;
            }
            if (seconds < 0 || seconds > MAX_TIME_LIMIT_SECONDS) {
                throw new IllegalArgumentException("--time-limit must be a whole number of seconds from 0 (no "
                        + "limit) to " + MAX_TIME_LIMIT_SECONDS + ", not " + Terminal.safe(value) + ".");
            }
            return Duration.ofSeconds(seconds);
        }
    }

    private final ScanOrchestrationService scanner;
    private final PrintStream err;
    private final Report report;

    ScanCommand(ScanOrchestrationService scanner, Report report, PrintStream err) {
        this.scanner = scanner;
        this.report = report;
        this.err = err;
    }

    /** @return the exit status for the worst result */
    int run(Options options) {
        int worst = EXIT_CLEAN;
        for (Path file : options.files()) {
            int status = scan(file, options);
            if (severity(status) > severity(worst)) {
                worst = status;
            }
        }
        report.finish();
        return worst;
    }

    private int scan(Path file, Options options) {
        String name = file.toString();
        byte[] pdf;
        try {
            pdf = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return failed(name, "no such file");
        } catch (IOException e) {
            return failed(name, Files.isDirectory(file) ? "is a directory" : "could not be read");
        }
        ScanResponse response;
        try {
            response = scanner.orchestrateScan(pdf, options.ai(), options.rules());
        } catch (UnscannableFileException e) {
            // Our own message, about the file: not a PDF, password-protected, too large
            return failed(name, e.getMessage());
        } catch (IOException | RuntimeException e) {
            return failed(name, "the scan failed (" + e.getClass().getSimpleName() + ")"
                    + (options.verbose() ? ": " + e.getMessage() : ". Run with -v for details."));
        }
        report.scanned(name, response);
        return exitCode(response.getVerdict().state());
    }

    private int failed(String name, String reason) {
        err.println("promptscanner: " + Terminal.safe(name) + ": " + Terminal.safe(reason));
        report.failed(name, reason);
        return EXIT_ERROR;
    }

    static int exitCode(Verdict.State state) {
        return switch (state) {
            case INJECTION -> EXIT_INJECTION;
            case INCONCLUSIVE -> EXIT_INCONCLUSIVE;
            case CLEAN -> EXIT_CLEAN;
        };
    }

    /**
     * An injection outranks everything: a script gating on the exit status must
     * not pass a batch because another file in it was unreadable. A file that
     * could not be scanned was examined less than an inconclusive one.
     */
    private static int severity(int status) {
        return switch (status) {
            case EXIT_INJECTION -> 3;
            case EXIT_ERROR -> 2;
            case EXIT_INCONCLUSIVE -> 1;
            default -> 0;
        };
    }
}
