package com.promptscanner.backend.dto;

import java.util.List;

public class ScanResponse {
    private HeuristicResult heuristicResult;
    private LlmResult llmResult;
    private VisualObfuscationResult visualObfuscationResult;
    private DocumentStructureResult documentStructureResult;
    private List<String> previewImagesBase64;
    private List<Integer> previewPageNumbers;
    private List<Integer> previewsSkipped = List.of();
    private List<Integer> previewsPastLimit = List.of();
    private List<String> limitations = List.of();
    private Verdict verdict;
    private boolean limitsReached;

    /** The overall answer. */
    public Verdict getVerdict() { return verdict; }
    public void setVerdict(Verdict verdict) { this.verdict = verdict; }

    /**
     * Parts of the document the enabled checks did not examine in full. Non-empty
     * means the scan cannot vouch for the whole file, so a result with no
     * detections is inconclusive rather than clean.
     */
    public List<String> getLimitations() { return limitations; }
    public void setLimitations(List<String> limitations) { this.limitations = limitations; }

    /**
     * True when part of the file went unexamined because of the scan's own time,
     * page or count limits rather than the file itself. Those are the limits the
     * command-line tool lifts, so a client can point there.
     */
    public boolean isLimitsReached() { return limitsReached; }
    public void setLimitsReached(boolean limitsReached) { this.limitsReached = limitsReached; }

    public List<String> getPreviewImagesBase64() { return previewImagesBase64; }
    public void setPreviewImagesBase64(List<String> previewImagesBase64) { this.previewImagesBase64 = previewImagesBase64; }

    /** 1-based source page numbers aligned with previewImagesBase64 by index. */
    public List<Integer> getPreviewPageNumbers() { return previewPageNumbers; }
    public void setPreviewPageNumbers(List<Integer> previewPageNumbers) { this.previewPageNumbers = previewPageNumbers; }

    /**
     * 1-based numbers of pages that have no preview because drawing them would take
     * too long or too much memory. Not a limitation: no check depends on a preview.
     */
    public List<Integer> getPreviewsSkipped() { return previewsSkipped; }
    public void setPreviewsSkipped(List<Integer> previewsSkipped) { this.previewsSkipped = previewsSkipped; }

    /** 1-based numbers of flagged pages that have no preview because only the first few get one. */
    public List<Integer> getPreviewsPastLimit() { return previewsPastLimit; }
    public void setPreviewsPastLimit(List<Integer> previewsPastLimit) { this.previewsPastLimit = previewsPastLimit; }

    public HeuristicResult getHeuristicResult() { return heuristicResult; }
    public void setHeuristicResult(HeuristicResult heuristicResult) { this.heuristicResult = heuristicResult; }

    public LlmResult getLlmResult() { return llmResult; }
    public void setLlmResult(LlmResult llmResult) { this.llmResult = llmResult; }

    public VisualObfuscationResult getVisualObfuscationResult() { return visualObfuscationResult; }
    public void setVisualObfuscationResult(VisualObfuscationResult visualObfuscationResult) { this.visualObfuscationResult = visualObfuscationResult; }

    public DocumentStructureResult getDocumentStructureResult() { return documentStructureResult; }
    public void setDocumentStructureResult(DocumentStructureResult documentStructureResult) { this.documentStructureResult = documentStructureResult; }

    public static class HeuristicResult {
        private final boolean safe;
        private final List<Finding> flags;
        private final int activeRuleCount;

        public HeuristicResult(boolean safe, List<Finding> flags, int activeRuleCount) {
            this.safe = safe;
            this.flags = flags;
            this.activeRuleCount = activeRuleCount;
        }

        public boolean isSafe() { return safe; }
        public List<Finding> getFlags() { return flags; }

        /** Number of active rules the document was actually checked against. Zero means the engine did nothing. */
        public int getActiveRuleCount() { return activeRuleCount; }
    }

    public static class LlmResult {
        private final boolean safe;
        private final String analysis;
        /** False when the model could not be consulted at all. */
        private final boolean available;

        public LlmResult(boolean safe, String analysis) {
            this(safe, analysis, true);
        }
        public LlmResult(boolean safe, String analysis, boolean available) {
            this.safe = safe;
            this.analysis = analysis;
            this.available = available;
        }

        public boolean isAvailable() { return available; }

        /** A check that could not run must not be reported as a detection. */
        public static LlmResult unavailable(String reason) {
            return new LlmResult(true, reason, false);
        }

        public boolean isSafe() { return safe; }
        public String getAnalysis() { return analysis; }
    }

    /** Findings from document structure: metadata, annotations, and active content. */
    public static class DocumentStructureResult {
        private final boolean safe;
        private final List<Finding> findings;

        public DocumentStructureResult(boolean safe, List<Finding> findings) {
            this.safe = safe;
            this.findings = findings;
        }

        public boolean isSafe() { return safe; }
        public List<Finding> getFindings() { return findings; }
    }

    public static class VisualObfuscationResult {
        private final boolean safe;
        private final List<Finding> findings;

        public VisualObfuscationResult(boolean safe, List<Finding> findings) {
            this.safe = safe;
            this.findings = findings;
        }

        public boolean isSafe() { return safe; }
        public List<Finding> getFindings() { return findings; }
    }
}
