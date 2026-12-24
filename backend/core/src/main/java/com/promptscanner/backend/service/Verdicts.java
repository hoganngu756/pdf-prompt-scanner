package com.promptscanner.backend.service;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.dto.Verdict;

/**
 * Collapses a scan's results into its verdict.
 *
 * Worked out here rather than by each client, so the web app and any other
 * client can never disagree about the same document.
 */
public final class Verdicts {

    private Verdicts() {}

    private static String plural(int n, String one, String many) {
        return n == 1 ? one : many;
    }

    public static Verdict decide(ScanResponse results) {
        int layers = 0;
        // Checks that examined the document; one that could not run is counted
        // in layers only, so "2 of 4" never counts it as having passed
        int ran = 0;
        int flagged = 0;
        // A check that could not run examined nothing, so it cannot vouch for the file
        boolean checkDidNotRun = false;
        // The structural checks find hidden text and suspicious structure, but
        // neither reads what the text says: an injection in plain sight passes both
        boolean textChecked = false;

        ScanResponse.VisualObfuscationResult visual = results.getVisualObfuscationResult();
        if (visual != null) {
            layers++;
            ran++;
            if (!visual.isSafe()) {
                flagged++;
            }
        }
        ScanResponse.DocumentStructureResult structure = results.getDocumentStructureResult();
        if (structure != null) {
            layers++;
            ran++;
            if (!structure.isSafe()) {
                flagged++;
            }
        }
        ScanResponse.HeuristicResult rules = results.getHeuristicResult();
        if (rules != null) {
            layers++;
            textChecked = true;
            if (rules.getActiveRuleCount() == 0) {
                checkDidNotRun = true;
            } else {
                ran++;
                if (!rules.isSafe()) {
                    flagged++;
                }
            }
        }
        ScanResponse.LlmResult ai = results.getLlmResult();
        if (ai != null) {
            layers++;
            textChecked = true;
            if (!ai.isAvailable()) {
                checkDidNotRun = true;
            } else {
                ran++;
                if (!ai.isSafe()) {
                    flagged++;
                }
            }
        }

        if (flagged > 0) {
            String of = ran == layers
                    ? flagged + " of " + ran + " " + plural(ran, "check", "checks")
                    : flagged + " of the " + ran + " " + plural(ran, "check", "checks") + " that ran";
            return new Verdict(Verdict.State.INJECTION, "Injection detected",
                    of + " flagged this document. Do not pass it to an AI system unmodified.");
        }
        // Content that was never analysed is where a padded document puts its payload
        if (results.getLimitations() != null && !results.getLimitations().isEmpty()) {
            return new Verdict(Verdict.State.INCONCLUSIVE, "Inconclusive",
                    "Part of this document could not be analysed, so it has not been fully examined.");
        }
        if (checkDidNotRun) {
            return new Verdict(Verdict.State.INCONCLUSIVE, "Inconclusive",
                    "A check could not run properly, so this document has not been fully examined.");
        }
        if (!textChecked) {
            return new Verdict(Verdict.State.INCONCLUSIVE, "Inconclusive",
                    "The text was not checked for injected instructions. Turn on heuristic rules or AI "
                            + "analysis and scan again.");
        }
        return new Verdict(Verdict.State.CLEAN, "No injection found",
                "All " + layers + " checks passed. No hidden instructions, disguised text, or suspicious "
                        + "document structure were detected.");
    }
}
