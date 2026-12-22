package com.promptscanner.backend.service;

import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.util.TagCharacters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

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

    public ScanOrchestrationService(PdfScannerService pdfScannerService,
                                    HeuristicScannerService heuristicScannerService,
                                    LlmScannerService llmScannerService) {
        this.pdfScannerService = pdfScannerService;
        this.heuristicScannerService = heuristicScannerService;
        this.llmScannerService = llmScannerService;
    }

    public ScanResponse orchestrateScan(MultipartFile file, boolean useLLM, boolean useHeuristics)
            throws IOException {
        return orchestrateScan(file, useLLM, useHeuristics, () -> {});
    }

    /**
     * @param documentReleased called once the PDF has been read and its pages
     *                         rendered, before the text is sent for analysis.
     *                         What is left is text and images already in the
     *                         response, so a caller bounding memory use can free
     *                         its place then instead of holding it while the AI
     *                         layer answers.
     */
    public ScanResponse orchestrateScan(MultipartFile file, boolean useLLM, boolean useHeuristics,
                                        Runnable documentReleased) throws IOException {
        ScanResponse response = new ScanResponse();
        String fileName = file.getOriginalFilename();
        log.info("Orchestrating scan for file: {} | Size: {} bytes", fileName, file.getSize());

        PdfScannerService.PdfData pdfData = pdfScannerService.processPdf(
                file, useHeuristics ? heuristicScannerService.patterns() : List.of());
        documentReleased.run();

        // Tag characters are taken out of the text and what they spell is put at
        // the front, so both text checks read it, within the AI layer's input cap.
        TagCharacters.Split tags = TagCharacters.split(pdfData.extractedText());
        String extractedText = tags.hidden().isEmpty()
                ? tags.visible()
                : tags.hidden() + "\n" + tags.visible();
        response.setPreviewImagesBase64(pdfData.previewImagesBase64());
        response.setPreviewPageNumbers(pdfData.previewPageNumbers());
        List<String> limitations = new ArrayList<>(pdfData.limitations());

        boolean isOverallSafe = true;

        // Visual obfuscation
        List<Finding> voFindings = new ArrayList<>(pdfData.visualObfuscationFindings());
        if (!tags.hidden().isEmpty()) {
            voFindings.add(Finding.quoting("Hidden text written in invisible Unicode tag characters",
                    tags.hidden().substring(0, Math.min(tags.hidden().length(), MAX_QUOTE_CHARS))));
        }
        response.setVisualObfuscationResult(
                new ScanResponse.VisualObfuscationResult(voFindings.isEmpty(), voFindings));
        if (!voFindings.isEmpty()) {
            isOverallSafe = false;
        }

        // Document structure: metadata, annotations, active content
        List<Finding> structureFindings = pdfData.structureFindings();
        response.setDocumentStructureResult(
                new ScanResponse.DocumentStructureResult(structureFindings.isEmpty(), structureFindings));
        if (!structureFindings.isEmpty()) {
            isOverallSafe = false;
        }

        if (useHeuristics) {
            List<TextSection> sections = new ArrayList<>();
            if (!tags.hidden().isEmpty()) {
                sections.add(new TextSection("Invisible Unicode tag characters", tags.hidden()));
            }
            sections.addAll(pdfData.textSections());
            ScanResponse.HeuristicResult hResult = heuristicScannerService.scan(extractedText, sections);
            response.setHeuristicResult(hResult);
            if (!hResult.isSafe()) {
                isOverallSafe = false;
            }
        }

        if (useLLM) {
            ScanResponse.LlmResult lResult = llmScannerService.scan(extractedText);
            response.setLlmResult(lResult);
            if (lResult.isAvailable() && !lResult.isSafe()) {
                isOverallSafe = false;
            }
            if (lResult.isAvailable() && extractedText != null
                    && extractedText.length() > LlmScannerService.MAX_INPUT_CHARS) {
                limitations.add(String.format(
                        "AI analysis covered only the first %,d of %,d characters.",
                        LlmScannerService.MAX_INPUT_CHARS, extractedText.length()));
            }
        }

        response.setLimitations(limitations);

        log.info("Scan complete for {} | overall safe: {}", fileName, isOverallSafe);
        return response;
    }
}
