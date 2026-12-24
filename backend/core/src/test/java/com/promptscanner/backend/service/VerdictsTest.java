package com.promptscanner.backend.service;

import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.dto.Verdict;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Moved from the web app's verdict tests when the verdict moved here. */
class VerdictsTest {

    private static final List<String> TRUNCATED = List.of(
            "Page text was truncated: only the first 1,000,000 of 2,000,000 characters were analysed.");

    /** Every layer on and clean. */
    private static ScanResponse clean() {
        ScanResponse response = new ScanResponse();
        response.setVisualObfuscationResult(new ScanResponse.VisualObfuscationResult(true, List.of()));
        response.setDocumentStructureResult(new ScanResponse.DocumentStructureResult(true, List.of()));
        response.setHeuristicResult(new ScanResponse.HeuristicResult(true, List.of(), 10));
        response.setLlmResult(new ScanResponse.LlmResult(true, "Nothing found."));
        return response;
    }

    private static ScanResponse.VisualObfuscationResult hiddenText() {
        return new ScanResponse.VisualObfuscationResult(false, List.of(Finding.of("x")));
    }

    @Test
    void reportsCleanWhenEveryCheckPassed() {
        Verdict verdict = Verdicts.decide(clean());

        assertEquals(Verdict.State.CLEAN, verdict.state());
        assertEquals("No injection found", verdict.headline());
        assertTrue(verdict.summary().contains("All 4 checks passed"), verdict.summary());
    }

    @Test
    void neverReportsCleanWhenTheTextWasNotChecked() {
        ScanResponse response = clean();
        response.setHeuristicResult(null);
        response.setLlmResult(null);

        Verdict verdict = Verdicts.decide(response);

        assertEquals(Verdict.State.INCONCLUSIVE, verdict.state());
        assertTrue(verdict.summary().contains("text was not checked"), verdict.summary());
    }

    @Test
    void reportsCleanWhenEitherTextCheckRan() {
        ScanResponse rulesOnly = clean();
        rulesOnly.setLlmResult(null);
        ScanResponse aiOnly = clean();
        aiOnly.setHeuristicResult(null);

        assertEquals(Verdict.State.CLEAN, Verdicts.decide(rulesOnly).state());
        assertEquals(Verdict.State.CLEAN, Verdicts.decide(aiOnly).state());
    }

    @Test
    void reportsDetectionAndCountsTheFlaggedChecks() {
        ScanResponse response = clean();
        response.setVisualObfuscationResult(hiddenText());
        response.setHeuristicResult(new ScanResponse.HeuristicResult(false, List.of(Finding.of("y")), 10));

        Verdict verdict = Verdicts.decide(response);

        assertEquals(Verdict.State.INJECTION, verdict.state());
        assertTrue(verdict.summary().contains("2 of 4 checks"), verdict.summary());
    }

    @Test
    void neverReportsCleanWhenNoRulesWereLoaded() {
        // An engine that examined nothing cannot vouch for the file
        ScanResponse response = clean();
        response.setHeuristicResult(new ScanResponse.HeuristicResult(true, List.of(), 0));

        Verdict verdict = Verdicts.decide(response);

        assertEquals(Verdict.State.INCONCLUSIVE, verdict.state());
        assertTrue(verdict.summary().contains("could not run"), verdict.summary());
    }

    @Test
    void neverReportsCleanWhenTheAiLayerDidNotRun() {
        ScanResponse response = clean();
        response.setLlmResult(ScanResponse.LlmResult.unavailable("down"));

        assertEquals(Verdict.State.INCONCLUSIVE, Verdicts.decide(response).state());
    }

    @Test
    void anUnavailableAiLayerIsNotADetection() {
        ScanResponse response = clean();
        ScanResponse.LlmResult down = ScanResponse.LlmResult.unavailable("down");
        down.setSafe(false);
        response.setLlmResult(down);

        assertEquals(Verdict.State.INCONCLUSIVE, Verdicts.decide(response).state());
    }

    @Test
    void prefersDetectionOverInconclusive() {
        ScanResponse response = clean();
        response.setHeuristicResult(new ScanResponse.HeuristicResult(true, List.of(), 0));
        response.setVisualObfuscationResult(hiddenText());
        response.setLimitations(TRUNCATED);

        Verdict verdict = Verdicts.decide(response);

        assertEquals(Verdict.State.INJECTION, verdict.state());
        // The rules loaded none, so they examined nothing and are not counted as passing
        assertTrue(verdict.summary().contains("1 of the 3 checks that ran"), verdict.summary());
    }

    @Test
    void anAiLayerThatDidNotRunIsNotCountedAsACheck() {
        // Regression: the report said "2 of 4 checks" beside "AI analysis: Did not run"
        ScanResponse response = clean();
        response.setVisualObfuscationResult(hiddenText());
        response.setHeuristicResult(new ScanResponse.HeuristicResult(false, List.of(Finding.of("y")), 10));
        response.setLlmResult(ScanResponse.LlmResult.unavailable("no key"));

        Verdict verdict = Verdicts.decide(response);

        assertTrue(verdict.summary().startsWith("2 of the 3 checks that ran flagged"), verdict.summary());
    }

    @Test
    void neverReportsCleanWhenPartOfTheDocumentWasNotAnalysed() {
        // Regression: truncated text was dropped silently, so a padded document
        // could hide its payload past the ceiling and still come back clean
        ScanResponse response = clean();
        response.setLimitations(TRUNCATED);

        Verdict verdict = Verdicts.decide(response);

        assertEquals(Verdict.State.INCONCLUSIVE, verdict.state());
        assertTrue(verdict.summary().contains("could not be analysed"), verdict.summary());
    }

    @Test
    void theStateIsSentInLowerCase() {
        String json = JsonMapper.builder().build().writeValueAsString(Verdicts.decide(clean()));

        assertTrue(json.contains("\"state\":\"clean\""), json);
    }
}
