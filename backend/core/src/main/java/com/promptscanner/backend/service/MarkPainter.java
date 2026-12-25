package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.blend.BlendComposite;
import org.apache.pdfbox.pdmodel.graphics.blend.BlendMode;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.GeneralPath;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Paints the marks onto a page that is already drawn. Written into the page
 * instead, they would lie under its annotations, which can be the very thing
 * that hides the text.
 */
final class MarkPainter {

    private static final float HIGHLIGHT_ALPHA = 0.4f;

    /** Pixels, half of which show around the letter. */
    private static final float EDGE_WIDTH = 4f;

    /** Points looked at along each side of an area to tell what it is painted on. */
    private static final int SAMPLES_PER_SIDE = 24;

    private final BufferedImage image;
    private final AffineTransform pageToImage;

    /** @param pageToImage from the page's own coordinates to pixels */
    MarkPainter(BufferedImage image, AffineTransform pageToImage) {
        this.image = image;
        this.pageToImage = pageToImage;
    }

    void paint(List<PageMarks.Highlight> highlights, List<PageMarks.RevealedGlyph> glyphs) throws IOException {
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            reveal(graphics, glyphs, highlight(graphics, highlights));
        } finally {
            graphics.dispose();
        }
    }

    /** A highlighted area in pixels, and whether what it lies on is dark. */
    private record Marked(Shape area, Rectangle2D bounds, boolean dark) {}

    private List<Marked> highlight(Graphics2D graphics, List<PageMarks.Highlight> highlights) {
        List<Marked> marked = new ArrayList<>();
        graphics.setColor(Color.YELLOW);
        for (PageMarks.Highlight highlight : highlights) {
            Shape area = onImage(highlight.corners());
            boolean dark = isDark(area);
            // Multiplying keeps dark text crisp but leaves black black, so a dark area is tinted instead
            graphics.setComposite(dark
                    ? AlphaComposite.getInstance(AlphaComposite.SRC_OVER, HIGHLIGHT_ALPHA)
                    : BlendComposite.getInstance(BlendMode.MULTIPLY, HIGHLIGHT_ALPHA));
            graphics.fill(area);
            marked.add(new Marked(area, area.getBounds2D(), dark));
        }
        return marked;
    }

    private record Letter(Shape outline, boolean white, boolean edged) {}

    /**
     * Draws unseen text again on top of its highlight: black, or white where the
     * highlight is dark. One colour for a whole highlight reads better than letters
     * that change with every stripe of a picture; a letter standing on the
     * opposite of the rest is given an edge instead.
     */
    private void reveal(Graphics2D graphics, List<PageMarks.RevealedGlyph> glyphs, List<Marked> marked)
            throws IOException {
        if (glyphs.isEmpty()) {
            return;
        }
        PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        List<Letter> letters = new ArrayList<>();
        // All judged before any is drawn, so that none is judged by its neighbours
        for (PageMarks.RevealedGlyph glyph : glyphs) {
            Shape outline = outlineOf(glyph, font);
            if (outline != null) {
                Shape box = onImage(boxOf(glyph));
                boolean onDark = isDark(box);
                Rectangle2D bounds = box.getBounds2D();
                double x = bounds.getCenterX(), y = bounds.getCenterY();
                boolean white = marked.stream()
                        .filter(mark -> mark.bounds().contains(x, y) && mark.area().contains(x, y))
                        .findFirst().map(Marked::dark).orElse(onDark);
                letters.add(new Letter(outline, white, white != onDark));
            }
        }
        graphics.setComposite(AlphaComposite.SrcOver);
        // Edges first, so that none lies over the letter beside it
        graphics.setStroke(new BasicStroke(EDGE_WIDTH, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        for (Letter letter : letters) {
            if (letter.edged()) {
                graphics.setColor(letter.white() ? Color.BLACK : Color.WHITE);
                graphics.draw(letter.outline());
            }
        }
        for (Letter letter : letters) {
            graphics.setColor(letter.white() ? Color.WHITE : Color.BLACK);
            graphics.fill(letter.outline());
        }
    }

    /** The glyph's letters in Helvetica, in pixels. Null when there is nothing to draw. */
    private Shape outlineOf(PageMarks.RevealedGlyph glyph, PDType1Font font) throws IOException {
        if (glyph.text() == null || glyph.text().isBlank()) {
            return null;
        }
        byte[] codes;
        try {
            codes = font.encode(glyph.text());
        } catch (IllegalArgumentException e) {
            return null; // Helvetica has no glyph for it; the highlight still marks it.
        }
        GeneralPath letters = new GeneralPath();
        float width = 0;
        for (byte code : codes) {
            AffineTransform place = AffineTransform.getTranslateInstance(width, 0);
            place.concatenate(font.getFontMatrix().createAffineTransform());
            letters.append(font.getNormalizedPath(code & 0xFF).getPathIterator(place), false);
            width += font.getWidth(code & 0xFF) / 1000;
        }
        // Fit the width the original occupied, so letters neither overlap nor gap.
        float across = width > 0 && glyph.width() > 0 ? glyph.width() / width : glyph.size();
        // Turned as the original is
        AffineTransform place = new AffineTransform(pageToImage);
        place.concatenate(new AffineTransform(glyph.along()[0], glyph.along()[1],
                glyph.up()[0], glyph.up()[1], glyph.x(), glyph.y()));
        place.scale(across, glyph.size());
        return place.createTransformedShape(letters);
    }

    /** The area the glyph stands on, from its baseline to about the height of a capital. */
    private static float[] boxOf(PageMarks.RevealedGlyph glyph) {
        float width = glyph.width() > 0 ? glyph.width() : glyph.size() / 2;
        float height = glyph.size() * 0.7f;
        float alongX = glyph.along()[0] * width, alongY = glyph.along()[1] * width;
        float upX = glyph.up()[0] * height, upY = glyph.up()[1] * height;
        return new float[] {
                glyph.x(), glyph.y(), glyph.x() + alongX, glyph.y() + alongY,
                glyph.x() + alongX + upX, glyph.y() + alongY + upY, glyph.x() + upX, glyph.y() + upY};
    }

    private Shape onImage(float[] corners) {
        GeneralPath path = new GeneralPath();
        path.moveTo(corners[0], corners[1]);
        for (int i = 2; i < corners.length; i += 2) {
            path.lineTo(corners[i], corners[i + 1]);
        }
        path.closePath();
        return pageToImage.createTransformedShape(path);
    }

    /** Whether most of what the image shows in the area is nearer black than white. */
    private boolean isDark(Shape area) {
        Rectangle box = area.getBounds().intersection(new Rectangle(image.getWidth(), image.getHeight()));
        if (box.isEmpty()) {
            return false;
        }
        int stepX = Math.max(1, box.width / SAMPLES_PER_SIDE);
        int stepY = Math.max(1, box.height / SAMPLES_PER_SIDE);
        int dark = 0;
        int seen = 0;
        for (int y = box.y; y < box.y + box.height; y += stepY) {
            for (int x = box.x; x < box.x + box.width; x += stepX) {
                if (!area.contains(x + 0.5, y + 0.5)) {
                    continue;
                }
                int rgb = image.getRGB(x, y);
                int brightness = (299 * (rgb >> 16 & 0xFF) + 587 * (rgb >> 8 & 0xFF) + 114 * (rgb & 0xFF)) / 1000;
                seen++;
                if (brightness < 128) {
                    dark++;
                }
            }
        }
        return dark * 2 > seen;
    }
}
