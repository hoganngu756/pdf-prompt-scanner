package com.promptscanner.backend.cli;

import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.dto.Verdict;

import java.io.PrintStream;
import java.util.List;

/**
 * Prints one scan for a person to read.
 *
 * Everything that came from the document, or from the AI reading it, goes
 * through {@link Terminal#safe}, and so do the file name and the findings'
 * descriptions. Only the verdict's fixed wording is printed as it is.
 */
final class TextReport implements Report {

    /** Long enough to judge a quote by, short enough to keep the report readable. */
    static final int MAX_QUOTE_CHARS = 200;
    static final int MAX_ANALYSIS_CHARS = 600;

    private static final String RESET = "\u001b[0m";
    private static final String BOLD = "\u001b[1m";
    private static final String RED = "\u001b[31m";
    private static final String GREEN = "\u001b[32m";
    private static final String YELLOW = "\u001b[33m";

    private final PrintStream out;
    private final boolean colour;
    private boolean printedOne;

    TextReport(PrintStream out, boolean colour) {
        this.out = out;
        this.colour = colour;
    }

    @Override
    public void failed(String fileName, String reason) {
        // Already on stderr, which is where a person running it looks for errors
    }

    @Override
    public void finish() {
    }

    @Override
    public void scanned(String fileName, ScanResponse response) {
        if (printedOne) {
            out.println();
        }
        printedOne = true;
        Verdict verdict = response.getVerdict();
        out.println(styled(BOLD, Terminal.safe(fileName) + ": ")
                + styled(BOLD + colourOf(verdict.state()), verdict.headline()));
        out.println("  " + verdict.summary());

        ScanResponse.VisualObfuscationResult visual = response.getVisualObfuscationResult();
        if (visual != null && !visual.isSafe()) {
            findings("Visual obfuscation", visual.getFindings());
        }
        ScanResponse.DocumentStructureResult structure = response.getDocumentStructureResult();
        if (structure != null && !structure.isSafe()) {
            findings("Document structure", structure.getFindings());
        }
        ScanResponse.HeuristicResult rules = response.getHeuristicResult();
        if (rules != null) {
            if (rules.getActiveRuleCount() == 0) {
                section("Heuristic rules");
                out.println("    No rules were loaded, so the text was not checked against any.");
            } else if (!rules.isSafe()) {
                findings("Heuristic rules", rules.getFlags());
            }
        }
        ScanResponse.LlmResult ai = response.getLlmResult();
        if (ai != null && (!ai.isAvailable() || !ai.isSafe())) {
            section("AI context analysis" + (ai.isAvailable() ? "" : " (did not run)"));
            out.println("    " + Terminal.safe(Terminal.shorten(ai.getAnalysis(), MAX_ANALYSIS_CHARS)));
        }
        List<String> limitations = response.getLimitations();
        if (limitations != null && !limitations.isEmpty()) {
            section("Not fully examined");
            for (String limitation : limitations) {
                out.println("    - " + Terminal.safe(limitation));
            }
            if (response.isLimitsReached()) {
                // The tool lifts every other such limit, so this is its time limit
                out.println("    Time ran out before the whole file was examined. Run it again with a longer "
                        + "--time-limit, or --time-limit 0 for none.");
            }
        }
    }

    private void findings(String layer, List<Finding> findings) {
        section(layer);
        if (findings == null) {
            return;
        }
        for (Finding finding : findings) {
            String where = finding.location() == null ? ""
                    : " (" + Terminal.safe(Terminal.shorten(finding.location(), MAX_QUOTE_CHARS)) + ")";
            out.println("    - " + Terminal.safe(finding.description()) + where);
            if (finding.quote() != null && !finding.quote().isBlank()) {
                // Quoted and indented, so the document's words are never read as the scanner's
                out.println("      \"" + Terminal.safe(Terminal.shorten(finding.quote(), MAX_QUOTE_CHARS)) + "\"");
            }
        }
    }

    private void section(String title) {
        out.println();
        out.println("  " + styled(BOLD, title));
    }

    private String colourOf(Verdict.State state) {
        return switch (state) {
            case INJECTION -> RED;
            case CLEAN -> GREEN;
            case INCONCLUSIVE -> YELLOW;
        };
    }

    private String styled(String style, String text) {
        return colour ? style + text + RESET : text;
    }
}
