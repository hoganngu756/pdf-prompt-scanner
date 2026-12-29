package com.promptscanner.backend.service;

import com.promptscanner.backend.config.ScannerSettings;
import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.util.TagCharacters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Runs the enabled checks over one document and assembles the response.
 *
 * Nothing is persisted: scan results are returned to the caller and forgotten.
 * The browser keeps its own local history, so no record of anyone's document
 * ever touches the server.
 */
@Service
public class ScanOrchestrationService {

    private static final Logger log = LoggerFactory.getLogger(ScanOrchestrationService.class);

    private static final int MAX_QUOTE_CHARS = 2000;

    private final PdfScannerService pdfScannerService;
    private final HeuristicScannerService heuristicScannerService;
    private final LlmScannerService llmScannerService;
    private final ScannerSettings settings;

    public ScanOrchestrationService(PdfScannerService pdfScannerService,
                                    HeuristicScannerService heuristicScannerService,
                                    LlmScannerService llmScannerService,
                                    ScannerSettings settings) {
        this.pdfScannerService = pdfScannerService;
        this.heuristicScannerService = heuristicScannerService;
        this.llmScannerService = llmScannerService;
        this.settings = settings;
    }

    public ScanResponse orchestrateScan(byte[] pdf, boolean useLLM, boolean useHeuristics) throws IOException {
        return orchestrateScan(pdf, useLLM, useHeuristics, () -> {}, () -> true);
    }

    /**
     * @param documentReleased called once the PDF has been read and its pages
     *                         rendered, before the text is sent for analysis.
     *                         What is left is text and images already in the
     *                         response, so a caller bounding memory use can free
     *                         its place then instead of holding it while the AI
     *                         layer answers.
     * @param clientAiAllowance spends one of the caller's AI analyses, false if
     *                         none is left; asked only if the AI is about to run
     */
    public ScanResponse orchestrateScan(byte[] pdf, boolean useLLM, boolean useHeuristics,
                                        Runnable documentReleased, BooleanSupplier clientAiAllowance) throws IOException {
        ScanResponse response = new ScanResponse();
        // File names are left out of the log: they can say what a private document
        // is about. A random ID ties this scan's lines together instead.
        String scanId = java.util.HexFormat.of().toHexDigits(java.util.concurrent.ThreadLocalRandom.current().nextInt());
        log.info("Scan {} started | size: {} bytes", scanId, pdf.length);

        PdfScannerService.PdfData pdfData = pdfScannerService.processPdf(
                pdf, useHeuristics ? heuristicScannerService.patterns() : List.of());
        documentReleased.run();

        // Tag characters are taken out of the text and what they spell is put at
        // the front, so both text checks read it, within the AI layer's input cap.
        TagCharacters.Split tags = TagCharacters.split(pdfData.extractedText());
        String extractedText = tags.hidden().isEmpty()
                ? tags.visible()
                : tags.hidden() + "\n" + tags.visible();
        response.setPreviewImagesBase64(pdfData.previewImagesBase64());
        response.setPreviewPageNumbers(pdfData.previewPageNumbers());
        response.setPreviewsSkipped(pdfData.previewsSkipped());
        response.setPreviewsPastLimit(pdfData.previewsPastLimit());
        List<String> limitations = new ArrayList<>(pdfData.limitations());
        boolean limitsReached = pdfData.limitsReached();

        // Visual obfuscation
        List<Finding> voFindings = new ArrayList<>(pdfData.visualObfuscationFindings());
        if (!tags.hidden().isEmpty()) {
            voFindings.add(Finding.quoting("Hidden text written in invisible Unicode tag characters",
                    tags.hidden().substring(0, Math.min(tags.hidden().length(), MAX_QUOTE_CHARS))));
        }
        response.setVisualObfuscationResult(
                new ScanResponse.VisualObfuscationResult(voFindings.isEmpty(), voFindings));

        // Document structure: metadata, annotations, active content
        List<Finding> structureFindings = pdfData.structureFindings();
        response.setDocumentStructureResult(
                new ScanResponse.DocumentStructureResult(structureFindings.isEmpty(), structureFindings));

        if (useHeuristics) {
            List<TextSection> sections = new ArrayList<>();
            if (!tags.hidden().isEmpty()) {
                sections.add(new TextSection("Invisible Unicode tag characters", tags.hidden()));
            }
            sections.addAll(pdfData.textSections());
            HeuristicScannerService.Check rules = heuristicScannerService.check(
                    extractedText, sections, settings.scan().ruleTimeLimit());
            response.setHeuristicResult(rules.result());
            if (rules.rulesNotRun() > 0) {
                limitsReached = true;
                limitations.add(String.format("Time ran out before %,d of %,d wording rules were checked against "
                        + "all of the text.", rules.rulesNotRun(), rules.result().getActiveRuleCount()));
            }
        }

        if (useLLM) {
            ScanResponse.LlmResult lResult = llmScannerService.scan(extractedText, clientAiAllowance);
            response.setLlmResult(lResult);
            if (lResult.isAvailable() && extractedText != null
                    && extractedText.length() > LlmScannerService.MAX_INPUT_CHARS) {
                limitations.add(String.format(
                        "AI analysis covered only the first %,d of %,d characters.",
                        LlmScannerService.MAX_INPUT_CHARS, extractedText.length()));
            }
        }

        response.setLimitations(limitations);
        response.setLimitsReached(limitsReached);
        response.setVerdict(Verdicts.decide(response));

        log.info("Scan {} complete | verdict: {}", scanId, response.getVerdict().state().json());
        return response;
    }
}
