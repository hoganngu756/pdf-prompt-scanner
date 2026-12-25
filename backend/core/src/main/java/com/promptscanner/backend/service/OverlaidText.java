package com.promptscanner.backend.service;

import org.apache.pdfbox.text.TextPosition;

import java.awt.Shape;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds text with other text drawn over it: a row of white block characters, or
 * one huge letter, hides a line as well as a white box does.
 *
 * Only says where that may be so, from the box around each later glyph's ink.
 * Whether the text beneath still shows is settled by drawing the page (see
 * {@link CoveredTextCheck}). Positions are from the crop box's lower left.
 */
final class OverlaidText {

    /** The side of the squares the page is divided into to look glyphs up by place, in points. */
    private static final float SQUARE_PT = 8;
    /** Look-ups allowed per page, for the same reason as {@link PaintedShapes} limits its own. */
    private static final long MAX_WORK_PER_PAGE = 20_000_000L;
    /** The same letter within this share of its size is a shadow or fake bold, and reads the same. */
    private static final float SAME_PLACE_EMS = 0.3f;

    private record Square(int column, int row) {}

    /** A glyph with nothing over it so far, by the middle of its outline. */
    private record Placed(TextPosition glyph, float x, float y, float[] rgb) {}

    private final Map<Square, List<Placed>> uncovered = new HashMap<>();
    private final Set<TextPosition> covered = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<TextPosition> covering = Collections.newSetFromMap(new IdentityHashMap<>());
    /** When each glyph was drawn, counted from the first on the page. */
    private final Map<TextPosition, Integer> order = new IdentityHashMap<>();
    private long work = 0;

    void startPage() {
        uncovered.clear();
        covered.clear();
        covering.clear();
        order.clear();
        work = 0;
    }

    /** Whether another glyph was drawn over this one's middle. */
    boolean isCovered(TextPosition tp) {
        return covered.contains(tp);
    }

    /**
     * The line as it was drawn: its glyphs without those that only serve to
     * cover the others, and in more than one part where texts drawn one after
     * another lie on top of each other. Sorted by place, as a line is read,
     * their letters are mixed.
     */
    List<List<TextPosition>> asDrawn(List<TextPosition> line) {
        List<TextPosition> words = line.stream().filter(tp -> !isOnlyACover(tp)).toList();
        if (!HiddenGlyphs.overlaps(words)) {
            return List.of(words);
        }
        List<TextPosition> inOrder = new ArrayList<>(words);
        inOrder.sort(Comparator.comparingInt(tp -> order.getOrDefault(tp, 0)));
        List<List<TextPosition>> texts = new ArrayList<>();
        List<TextPosition> text = new ArrayList<>();
        TextPosition previous = null;
        for (TextPosition tp : inOrder) {
            // Going back to an earlier place starts another text
            if (previous != null && SlantedText.gapBetween(previous, tp) < -SlantedText.widthOf(previous)
                    - 0.1f * GlyphGeometry.renderedSize(previous)) {
                texts.add(text);
                text = new ArrayList<>();
            }
            text.add(tp);
            previous = tp;
        }
        texts.add(text);
        return texts;
    }

    /** A block or other mark over a letter, or a letter over one with nothing over itself. */
    private boolean isOnlyACover(TextPosition tp) {
        return covering.contains(tp) && (!covered.contains(tp)
                || tp.getUnicode().codePoints().noneMatch(Character::isLetterOrDigit));
    }

    /**
     * Adds a glyph as it is drawn.
     *
     * @param ink the box around what it paints, or null when it hides nothing
     * @param rgb its colour, or null when that is not known
     * @return false when the page has asked for too much work to be followed further
     */
    boolean glyphDrawn(TextPosition tp, Shape ink, float[] rgb) {
        order.put(tp, order.size());
        if (work > MAX_WORK_PER_PAGE) {
            return false;
        }
        if (ink != null) {
            cover(tp, ink, rgb);
        }
        if (tp.getUnicode() != null && !tp.getUnicode().isBlank()) {
            float[] middle = GlyphGeometry.middleOf(tp);
            if (Float.isFinite(middle[0]) && Float.isFinite(middle[1])) {
                uncovered.computeIfAbsent(new Square(square(middle[0]), square(middle[1])), k -> new ArrayList<>(2))
                        .add(new Placed(tp, middle[0], middle[1], rgb));
            }
        }
        return work <= MAX_WORK_PER_PAGE;
    }

    private void cover(TextPosition tp, Shape shape, float[] rgb) {
        Rectangle2D ink = shape.getBounds2D();
        long columns = (long) square(ink.getMaxX()) - square(ink.getMinX()) + 1;
        long rows = (long) square(ink.getMaxY()) - square(ink.getMinY()) + 1;
        if (columns * rows > uncovered.size()) {
            // A glyph as big as the page: quicker to go through what is on it
            for (Iterator<List<Placed>> all = uncovered.values().iterator(); all.hasNext();) {
                if (cover(tp, shape, rgb, all.next())) {
                    all.remove();
                }
            }
            return;
        }
        for (int column = square(ink.getMinX()); column <= square(ink.getMaxX()); column++) {
            for (int row = square(ink.getMinY()); row <= square(ink.getMaxY()); row++) {
                work++;
                Square square = new Square(column, row);
                List<Placed> there = uncovered.get(square);
                if (there != null && cover(tp, shape, rgb, there)) {
                    uncovered.remove(square);
                }
            }
        }
    }

    /** Takes out the glyphs now covered; true when none is left. */
    private boolean cover(TextPosition tp, Shape ink, float[] rgb, List<Placed> there) {
        work += there.size() + 1;
        there.removeIf(placed -> {
            if (!ink.contains(placed.x(), placed.y()) || isSameLetterAgain(tp, rgb, placed)) {
                return false;
            }
            covered.add(placed.glyph());
            covering.add(tp);
            return true;
        });
        return there.isEmpty();
    }

    private static boolean isSameLetterAgain(TextPosition tp, float[] rgb, Placed placed) {
        if (rgb == null || placed.rgb() == null || !placed.glyph().getUnicode().equals(tp.getUnicode())
                || Contrast.between(rgb, placed.rgb()) >= Contrast.UNREADABLE) {
            return false;
        }
        float reach = SAME_PLACE_EMS * GlyphGeometry.renderedSize(tp);
        float[] middle = GlyphGeometry.middleOf(tp);
        return Math.abs(middle[0] - placed.x()) <= reach && Math.abs(middle[1] - placed.y()) <= reach;
    }

    private static int square(double at) {
        return (int) Math.floor(at / SQUARE_PT);
    }
}
