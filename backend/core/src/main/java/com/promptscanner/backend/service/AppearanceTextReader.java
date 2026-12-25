package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.OperatorName;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.io.StringWriter;
import java.util.List;

/**
 * Reads the text an annotation draws.
 *
 * A page's own content stream never includes it: a FreeText or stamp annotation
 * draws from its appearance stream, which viewers paint on top of the page and
 * which flattening tools merge into it. The text is real, and an annotation
 * flagged hidden is simply not painted by a viewer.
 *
 * The annotation is run on an empty page of its own, so only its text comes
 * back. Every operator is charged to the budget, since an appearance stream is
 * as free to nest forms as page content is.
 */
final class AppearanceTextReader extends PDFTextStripper {

    /** Glyphs kept per annotation. The parent holds every one until the page ends. */
    static final int MAX_GLYPHS = 20_000;

    private final OperatorBudget budget;
    private PDAnnotation target;
    private int glyphs;
    private boolean truncated;

    AppearanceTextReader(OperatorBudget budget) throws IOException {
        this.budget = budget;
    }

    /** Whether the last read stopped at the glyph ceiling. */
    boolean wasTruncated() {
        return truncated;
    }

    /**
     * @throws OperatorBudget.Exceeded if the appearance asks for more work than allowed
     */
    String read(PDPage page, PDAnnotation annotation) throws IOException {
        target = annotation;
        glyphs = 0;
        truncated = false;
        budget.startPage();
        try (PDDocument scratch = new PDDocument()) {
            PDPage blank = new PDPage(page.getMediaBox());
            scratch.addPage(blank);
            // The annotation is drawn when this content ends, see processOperator.
            try (PDPageContentStream content = new PDPageContentStream(scratch, blank)) {
                content.saveGraphicsState();
                content.restoreGraphicsState();
            }
            StringWriter out = new StringWriter();
            writeText(scratch, out);
            return out.toString();
        } finally {
            target = null;
        }
    }

    @Override
    protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
        budget.charge();
        super.processOperator(operator, operands);
        if (target != null && OperatorName.RESTORE.equals(operator.getName())) {
            PDAnnotation annotation = target;
            target = null;
            showAnnotation(annotation);
        }
    }

    @Override
    protected void processTextPosition(TextPosition text) {
        budget.chargeGlyph();
        if (glyphs++ >= MAX_GLYPHS) {
            truncated = true;
            return;
        }
        setSuppressDuplicateOverlappingText(SlantedText.leavesDuplicatesTo(text));
        super.processTextPosition(text);
    }

    @Override
    protected void writePage() throws IOException {
        SlantedText.writePage(charactersByArticle, new java.util.IdentityHashMap<>(), super::writePage);
    }
}
