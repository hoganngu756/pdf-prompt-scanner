package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.pdmodel.DefaultResourceCache;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.color.PDPattern;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.pdmodel.graphics.pattern.PDShadingPattern;
import org.apache.pdfbox.pdmodel.graphics.pattern.PDTilingPattern;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShading;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.util.Matrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Turns flagged pages into highlighted PNG previews.
 *
 * Split out of PdfScannerService so that rendering — which is pure geometry and
 * image work — can be reasoned about and tested without text extraction or OCR.
 */
@Service
public class PdfPreviewRenderer {

    private static final Logger log = LoggerFactory.getLogger(PdfPreviewRenderer.class);

    /** Nominal preview resolution, reduced automatically for oversized pages. */
    private static final float PREVIEW_DPI = 150f;

    /**
     * Page dimensions come from the uploaded file, and the PDF spec allows a
     * 14400x14400pt MediaBox. At 150 DPI that is 30000x30000px -- a 3.6 GB bitmap
     * from a ~600 byte upload. Capping total output pixels keeps render cost
     * bounded regardless of what the document declares.
     */
    private static final double MAX_PREVIEW_PIXELS = 4_000_000d;

    /** Returned for a page whose declared size admits no usable in-budget DPI. */
    static final float DPI_UNRENDERABLE = 0f;

    /** Cap on how many pages are rendered per scan, whatever the document size. */
    private static final int MAX_RENDERED_PAGES = 5;

    /** Points along each side that PDFBox cuts an oversized tile of a pattern to. */
    private static final double MAX_TILE_EDGE = 3000;

    /** Time allowed for rendering all of one document's previews. */
    private static final Duration TIME_LIMIT = Duration.ofSeconds(10);

    /**
     * Rendered previews plus the 1-based source page numbers they correspond to,
     * the numbers of pages that were to be shown but could not be drawn, and those
     * of flagged pages past {@link #MAX_RENDERED_PAGES}.
     */
    public record Previews(List<String> imagesBase64, List<Integer> pageNumbers, List<Integer> skippedPages,
                           List<Integer> pagesPastLimit) {}

    /**
     * Chooses the largest DPI up to {@link #PREVIEW_DPI} that stays within the pixel
     * budget, or {@link #DPI_UNRENDERABLE} for a page whose declared geometry cannot
     * be rendered within it at all.
     */
    static float previewDpiFor(PDRectangle mediaBox) {
        return dpiFor(mediaBox, PREVIEW_DPI, MAX_PREVIEW_PIXELS);
    }

    /** The largest DPI up to {@code wanted} that keeps the page within {@code maxPixels}. */
    static float dpiFor(PDRectangle mediaBox, float wanted, double maxPixels) {
        float widthIn = Math.abs(mediaBox.getWidth()) / 72f;
        float heightIn = Math.abs(mediaBox.getHeight()) / 72f;
        if (widthIn <= 0 || heightIn <= 0) {
            return wanted;
        }
        double pixelsAtFullDpi = (widthIn * wanted) * (heightIn * wanted);
        if (pixelsAtFullDpi <= maxPixels) {
            return wanted;
        }
        // No lower clamp: a floor here would silently re-admit the very bitmaps the
        // budget exists to reject. A 276000pt MediaBox needs 0.52 DPI to land inside
        // 4 MP; flooring that at 12 DPI asks for 46000x46000 -- an 8 GB allocation
        // from a 520 byte upload. The unclamped value is self-bounding, since
        // inches * sqrt(BUDGET / inches^2) collapses to sqrt(BUDGET) either way.
        float scaled = (float) Math.sqrt(maxPixels / (widthIn * heightIn));
        // A MediaBox large enough to overflow the area computation leaves no DPI that
        // both renders a non-empty bitmap and respects the budget; such a page is
        // reported as unrenderable rather than clamped up into an allocation.
        return Float.isFinite(scaled) && scaled > 0f ? scaled : DPI_UNRENDERABLE;
    }

    /**
     * @param highlightsPerPage 0-based page index to the areas to highlight.
     *                          Pages absent from this map are not rendered, except
     *                          that page 1 is rendered when nothing was flagged so
     *                          the user still sees the document.
     */
    Previews render(PDDocument document, Map<Integer, List<PageMarks.Highlight>> highlightsPerPage,
                    Map<Integer, List<PageMarks.RevealedGlyph>> revealedPerPage, ScanTime time)
            throws IOException {
        return render(document, highlightsPerPage, revealedPerPage, new OperatorBudget(time.forCheck(TIME_LIMIT)));
    }

    Previews render(PDDocument document, Map<Integer, List<PageMarks.Highlight>> highlightsPerPage,
                    Map<Integer, List<PageMarks.RevealedGlyph>> revealedPerPage,
                    OperatorBudget budget) throws IOException {

        // In page order, which the map does not promise
        List<Integer> pagesToRender = new ArrayList<>(highlightsPerPage.keySet().stream().sorted().toList());
        List<Integer> pagesPastLimit = List.of();
        if (pagesToRender.isEmpty() && document.getNumberOfPages() > 0) {
            pagesToRender.add(0);
        }
        if (pagesToRender.size() > MAX_RENDERED_PAGES) {
            log.info("Limiting preview rendering to {} of {} flagged pages.",
                    MAX_RENDERED_PAGES, pagesToRender.size());
            pagesPastLimit = pagesToRender.stream().skip(MAX_RENDERED_PAGES).map(index -> index + 1).toList();
            pagesToRender = pagesToRender.subList(0, MAX_RENDERED_PAGES);
        }

        List<String> images = new ArrayList<>();
        List<Integer> pageNumbers = new ArrayList<>();
        List<Integer> skippedPages = new ArrayList<>();
        BoundedRenderer pdfRenderer = new BoundedRenderer(document, budget);

        for (int pageIndex : pagesToRender) {
            if (pageIndex < 0 || pageIndex >= document.getNumberOfPages()) {
                continue;
            }
            if (budget.isOutOfTime()) {
                log.warn("Preview time limit reached; page {} is not rendered.", pageIndex + 1);
                skippedPages.add(pageIndex + 1);
                continue;
            }
            PDPage page = document.getPage(pageIndex);
            float dpi = previewDpiFor(page.getMediaBox());
            if (dpi == DPI_UNRENDERABLE) {
                log.warn("Page {} declares an unrenderable MediaBox ({}x{}pt); skipping its preview.",
                        pageIndex + 1, page.getMediaBox().getWidth(), page.getMediaBox().getHeight());
                skippedPages.add(pageIndex + 1);
                continue;
            }
            if (dpi < PREVIEW_DPI) {
                log.warn("Page {} is {}x{}pt; reducing preview to {} DPI to stay within the pixel budget.",
                        pageIndex + 1, page.getMediaBox().getWidth(), page.getMediaBox().getHeight(), dpi);
            }

            budget.startPage();
            BufferedImage bim;
            try {
                bim = pdfRenderer.renderImageWithDPI(pageIndex, dpi);
            } catch (OperatorBudget.Exceeded e) {
                log.warn("Page {} exceeded the content stream budget; skipping its preview.", pageIndex + 1);
                skippedPages.add(pageIndex + 1);
                continue;
            }
            new MarkPainter(bim, pdfRenderer.pageToImage).paint(
                    highlightsPerPage.getOrDefault(pageIndex, List.of()),
                    revealedPerPage.getOrDefault(pageIndex, List.of()));
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(bim, "png", baos);
            images.add("data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray()));
            pageNumbers.add(pageIndex + 1);
        }

        return new Previews(images, pageNumbers, skippedPages, pagesPastLimit);
    }

    /** A page drawn to read its text back, and the resolution it was drawn at. */
    record PageImage(BufferedImage image, float dpi) {}

    /**
     * Draws one page in greyscale, unmarked, for OCR. Text in rendering mode 3 is
     * not drawn, so what comes back is only what a reader sees. Null when the
     * page cannot be drawn within the pixel or content budget.
     */
    PageImage renderForReading(PDDocument document, int pageIndex, float wantedDpi, double maxPixels,
                               OperatorBudget budget) throws IOException {
        return renderWithout(document, pageIndex, new GlyphSet(), wantedDpi, maxPixels, budget);
    }

    /** Glyphs to leave out of a drawing, known by their place on the page and their code. */
    static final class GlyphSet {
        /** Finer than any two glyphs a reader could tell apart. */
        private static final float PLACES_PER_POINT = 20;

        private record Place(int code, long x, long y) {}

        private final java.util.Set<Place> places = new java.util.HashSet<>();

        void add(PageMarks.RevealedGlyph glyph) {
            long x = Math.round(glyph.x() * PLACES_PER_POINT);
            long y = Math.round(glyph.y() * PLACES_PER_POINT);
            // And the places beside it, as the two readings of the page may round differently
            for (long column = x - 1; column <= x + 1; column++) {
                for (long row = y - 1; row <= y + 1; row++) {
                    places.add(new Place(glyph.code(), column, row));
                }
            }
        }

        boolean contains(Matrix at, int code) {
            return !places.isEmpty() && places.contains(new Place(code,
                    Math.round(at.getTranslateX() * PLACES_PER_POINT), Math.round(at.getTranslateY() * PLACES_PER_POINT)));
        }
    }

    /**
     * Draws one page in greyscale, with the given glyphs left out. Null when the
     * page cannot be drawn within the pixel or content budget.
     */
    PageImage renderWithout(PDDocument document, int pageIndex, GlyphSet leftOut, float wantedDpi,
                            double maxPixels, OperatorBudget budget) throws IOException {
        float dpi = dpiFor(document.getPage(pageIndex).getMediaBox(), wantedDpi, maxPixels);
        if (dpi == DPI_UNRENDERABLE) {
            return null;
        }
        budget.startPage();
        try {
            return new PageImage(new BoundedRenderer(document, budget, leftOut)
                    .renderImageWithDPI(pageIndex, dpi, org.apache.pdfbox.rendering.ImageType.GRAY), dpi);
        } catch (OperatorBudget.Exceeded e) {
            return null;
        }
    }

    /**
     * A renderer that leaves oversized images undrawn and abandons a page that
     * exceeds the content stream budget.
     *
     * The page bitmap is bounded by {@link #MAX_PREVIEW_PIXELS}, but drawing an
     * image decodes it at its own declared size first, whatever area it ends up
     * covering on the page. Skipping it costs a blank patch in a preview; decoding
     * it cost the whole request an OutOfMemoryError.
     */
    private static final class BoundedRenderer extends PDFRenderer {
        private final OperatorBudget budget;
        private final GlyphSet leftOut;

        /** From the coordinates of the page last drawn to pixels, its crop and rotation included. */
        private AffineTransform pageToImage = new AffineTransform();

        BoundedRenderer(PDDocument document, OperatorBudget budget) {
            this(document, budget, new GlyphSet());
        }

        BoundedRenderer(PDDocument document, OperatorBudget budget, GlyphSet leftOut) {
            super(document);
            this.budget = budget;
            this.leftOut = leftOut;
        }

        @Override
        protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
            return new PageDrawer(parameters) {
                private PDResources shadingToFill;

                @Override
                public void drawPage(Graphics2D g, PDRectangle pageSize) throws IOException {
                    // As PageDrawer goes on to do itself
                    pageToImage = g.getTransform();
                    pageToImage.translate(0, pageSize.getHeight());
                    pageToImage.scale(1, -1);
                    pageToImage.translate(-pageSize.getLowerLeftX(), -pageSize.getLowerLeftY());
                    super.drawPage(g, pageSize);
                }

                @Override
                protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
                    budget.charge();
                    super.processOperator(operator, operands);
                }

                @Override
                protected void showFontGlyph(Matrix textRenderingMatrix,
                                             org.apache.pdfbox.pdmodel.font.PDFont font, int code,
                                             org.apache.pdfbox.util.Vector displacement) throws IOException {
                    budget.chargeGlyph();
                    if (!leftOut.contains(textRenderingMatrix, code)) {
                        super.showFontGlyph(textRenderingMatrix, font, code, displacement);
                    }
                }

                @Override
                protected void showType3Glyph(Matrix textRenderingMatrix,
                                              org.apache.pdfbox.pdmodel.font.PDType3Font font, int code,
                                              org.apache.pdfbox.util.Vector displacement) throws IOException {
                    budget.chargeGlyph();
                    if (!leftOut.contains(textRenderingMatrix, code)) {
                        super.showType3Glyph(textRenderingMatrix, font, code, displacement);
                    }
                }

                @Override
                public void shadingFill(COSName shadingName) throws IOException {
                    PDShading shading = super.getResources().getShading(shadingName);
                    if (shading != null) {
                        checkMesh(shading, getGraphicsState().getCurrentTransformationMatrix());
                        TimedColorSpace.limit(shading, budget);
                        shadingToFill = holding(shading, shadingName);
                    }
                    try {
                        super.shadingFill(shadingName);
                    } finally {
                        shadingToFill = null;
                    }
                }

                /**
                 * PageDrawer looks the shading up again as it starts to fill, and may
                 * get a new one without the time limit, so it is handed this one. Only
                 * then: a soft mask it goes on to draw has resources of its own.
                 */
                @Override
                public PDResources getResources() {
                    PDResources resources = shadingToFill == null ? super.getResources() : shadingToFill;
                    shadingToFill = null;
                    return resources;
                }

                @Override
                protected Paint getPaint(PDColor color) throws IOException {
                    // As PageDrawer does itself, but for the time limit
                    if (color.getColorSpace() instanceof PDPattern patterns
                            && patterns.getPattern(color) instanceof PDShadingPattern pattern
                            && pattern.getShading() != null) {
                        PDShading shading = pattern.getShading();
                        Matrix toPage = Matrix.concatenate(getInitialMatrix(), pattern.getMatrix());
                        checkMesh(shading, toPage);
                        TimedColorSpace.limit(shading, budget);
                        return shading.toPaint(toPage);
                    }
                    long tile = color.getColorSpace() instanceof PDPattern patterns
                            && patterns.getPattern(color) instanceof PDTilingPattern tiling ? pixelsOf(tiling) : 0;
                    budget.hold(tile);
                    try {
                        return super.getPaint(color);
                    } finally {
                        budget.release(tile);
                    }
                }

                /** Of the picture PDFBox makes of one tile, before any of it is painted. */
                private long pixelsOf(PDTilingPattern tiling) {
                    PDRectangle box = tiling.getBBox();
                    if (box == null) {
                        return 0;
                    }
                    Matrix toPage = Matrix.concatenate(getInitialMatrix(), tiling.getMatrix());
                    double width = Math.abs((tiling.getXStep() == 0 ? box.getWidth() : tiling.getXStep())
                            * (double) toPage.getScalingFactorX());
                    double height = Math.abs((tiling.getYStep() == 0 ? box.getHeight() : tiling.getYStep())
                            * (double) toPage.getScalingFactorY());
                    if (width * height > MAX_TILE_EDGE * MAX_TILE_EDGE) {
                        width = Math.min(MAX_TILE_EDGE, width);
                        height = Math.min(MAX_TILE_EDGE, height);
                    }
                    return (long) (width * height * pixelsPerPoint() * pixelsPerPoint());
                }

                private void checkMesh(PDShading shading, Matrix toPage) throws IOException {
                    if (MeshCost.exceeds(shading, toPage, pixelsPerPoint())) {
                        throw new OperatorBudget.Exceeded();
                    }
                }

                private double pixelsPerPoint() {
                    return Math.sqrt(Math.abs(pageToImage.getDeterminant()));
                }

                /** A group, or a soft mask, is drawn on a picture of its own first. */
                @Override
                protected void processTransparencyGroup(PDTransparencyGroup group) throws IOException {
                    long pixels = pixelsOf(group);
                    budget.hold(pixels);
                    try {
                        super.processTransparencyGroup(group);
                    } finally {
                        budget.release(pixels);
                    }
                }

                private long pixelsOf(PDTransparencyGroup group) {
                    PDRectangle box = group.getBBox();
                    if (box == null) {
                        return 0;
                    }
                    Rectangle2D shown = box.transform(Matrix.concatenate(
                            getGraphicsState().getCurrentTransformationMatrix(), group.getMatrix())).getBounds2D()
                            .createIntersection(getGraphicsState().getCurrentClippingPath().getBounds2D());
                    return shown.isEmpty() ? 0
                            : (long) (shown.getWidth() * shown.getHeight() * pixelsPerPoint() * pixelsPerPoint());
                }

                @Override
                public void drawImage(PDImage image) throws IOException {
                    if (ImageBudget.exceeds(image)) {
                        log.warn("Leaving a {}x{} image out of the preview: over the pixel budget.",
                                image.getWidth(), image.getHeight());
                        return;
                    }
                    super.drawImage(image);
                }
            };
        }

        /** Resources with nothing in them but this shading. */
        private static PDResources holding(PDShading shading, COSName name) {
            COSObject reference = new COSObject(shading.getCOSObject());
            COSDictionary shadings = new COSDictionary();
            shadings.setItem(name, reference);
            COSDictionary resources = new COSDictionary();
            resources.setItem(COSName.SHADING, shadings);
            DefaultResourceCache cache = new DefaultResourceCache();
            cache.put(reference, shading);
            return new PDResources(resources, cache);
        }
    }
}
