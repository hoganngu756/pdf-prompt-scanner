package com.promptscanner.backend.service;

import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads lines that run at a slant.
 *
 * PDFTextStripper only puts together text running along the page's edges. A line
 * at another angle came out in pieces ("previo us instruct ions"), which a
 * person reads without noticing and no rule matches. Here such lines are taken
 * out, turned level and written after the rest of the page.
 *
 * A letter's own tilt is not enough to go by: a level line whose letters are
 * each tilted reads correctly as it is, and would come apart if turned. So a
 * glyph is taken only where others of the same tilt line up along that tilt
 * better than they do along the page.
 *
 * It also takes over dropping letters drawn twice (a way of faking bold) for
 * text that is turned at all. PDFTextStripper drops any letter close to another
 * of its kind, so a line crossing other text lost letters to it: see
 * {@link #leavesDuplicatesTo}.
 */
final class SlantedText {

    /** Less than this far off level, a line is read correctly as it is. */
    private static final double LEVEL_WITHIN_DEGREES = 1.5;
    /** Glyphs whose angles differ by no more than this can be on one line. */
    private static final double SAME_ANGLE_DEGREES = 2;
    /** How far along a line to look for its other glyphs, in ems, at the least. */
    private static final double MIN_REACH_EMS = 6;
    /**
     * Looked along far enough that a line at the wrong angle has left its
     * baseline by this much, in ems: a small tilt takes a while to show.
     */
    private static final double DRIFT_EMS = 0.8;
    /** How far apart two baselines can be and still be one, in ems. */
    private static final float BASELINE_EMS = 0.2f;
    /** With this share of an angle's glyphs on slanted lines, the stragglers are too. */
    private static final double MOSTLY = 0.8;

    private SlantedText() {}

    /** Writes the page from the glyphs its lists currently hold. */
    @FunctionalInterface
    interface PageWriter {
        void write() throws IOException;
    }

    /**
     * Writes the level text, then each set of slanted lines.
     *
     * @param articles  the stripper's glyphs for the page; left without the slanted ones
     * @param originals filled, while a slanted line is written, with the glyph on
     *                  the page that each levelled one stands for
     */
    static void writePage(List<List<TextPosition>> articles, Map<TextPosition, TextPosition> originals,
                          PageWriter writer) throws IOException {
        dropDuplicates(articles);
        List<List<TextPosition>> slanted = takeFrom(articles);
        writer.write();
        for (List<TextPosition> lines : slanted) {
            articles.forEach(List::clear);
            double angle = angleOf(lines.get(lines.size() / 2));
            for (TextPosition glyph : lines) {
                TextPosition level = levelled(glyph, angle);
                originals.put(level, glyph);
                articles.get(0).add(level);
            }
            writer.write();
            originals.clear();
        }
    }

    /**
     * The space between two glyphs of a line, along the line. PDFBox's own
     * coordinates give it for level text only.
     */
    static float gapBetween(TextPosition previous, TextPosition next) {
        if (!isTilted(previous)) {
            return next.getXDirAdj() - (previous.getXDirAdj() + previous.getWidthDirAdj());
        }
        double angle = angleOf(previous);
        return (float) (along(next, angle) - along(previous, angle)) - widthOf(previous);
    }

    /**
     * The glyph's width along its baseline. For text at a slant,
     * getWidthDirAdj is only the horizontal part of it.
     */
    static float widthOf(TextPosition tp) {
        double angle = angleOf(tp);
        Matrix m = tp.getTextMatrix();
        double advance = (tp.getEndX() - m.getTranslateX()) * Math.cos(angle)
                + (tp.getEndY() - m.getTranslateY()) * Math.sin(angle);
        return Math.max(tp.getWidthDirAdj(), (float) advance);
    }

    /**
     * Whether the stripper itself should look for a letter already drawn in this
     * one's place. It compares all the letters it is asked about with each other,
     * so only those running left to right are left to it.
     */
    static boolean leavesDuplicatesTo(TextPosition tp) {
        return Math.abs(angleOf(tp)) <= Math.toRadians(LEVEL_WITHIN_DEGREES) || !isPlaced(tp);
    }

    /** Where a letter was drawn, to within the distance at which another is the same one again. */
    private record Spot(String letter, int scale, long column, long row) {}

    /** Removes turned letters drawn again in the same place and direction, as the stripper does level ones. */
    private static void dropDuplicates(List<List<TextPosition>> articles) {
        List<TextPosition> turned = new ArrayList<>();
        for (List<TextPosition> article : articles) {
            for (TextPosition tp : article) {
                if (!leavesDuplicatesTo(tp) && tp.getUnicode() != null && !tp.getUnicode().isEmpty()) {
                    turned.add(tp);
                }
            }
        }
        Set<TextPosition> again = Collections.newSetFromMap(new IdentityHashMap<>());
        for (List<TextPosition> group : byAngle(turned)) {
            Map<Spot, List<TextPosition>> kept = new HashMap<>();
            for (TextPosition tp : group) {
                if (isDrawnAlready(tp, kept)) {
                    again.add(tp);
                }
            }
        }
        if (!again.isEmpty()) {
            articles.forEach(article -> article.removeIf(again::contains));
        }
    }

    private static boolean isDrawnAlready(TextPosition tp, Map<Spot, List<TextPosition>> kept) {
        // The stripper's own measure: a third of a letter's width
        float tolerance = Math.max(widthOf(tp) / tp.getUnicode().length() / 3, 0.01f);
        int scale = (int) Math.ceil(Math.log(tolerance) / Math.log(2));
        double cell = Math.pow(2, scale);
        float x = tp.getTextMatrix().getTranslateX();
        float y = tp.getTextMatrix().getTranslateY();
        long column = (long) Math.floor(x / cell);
        long row = (long) Math.floor(y / cell);
        for (long c = column - 1; c <= column + 1; c++) {
            for (long r = row - 1; r <= row + 1; r++) {
                for (TextPosition other : kept.getOrDefault(new Spot(tp.getUnicode(), scale, c, r), List.of())) {
                    if (Math.abs(other.getTextMatrix().getTranslateX() - x) <= tolerance
                            && Math.abs(other.getTextMatrix().getTranslateY() - y) <= tolerance) {
                        return true;
                    }
                }
            }
        }
        kept.computeIfAbsent(new Spot(tp.getUnicode(), scale, column, row), k -> new ArrayList<>()).add(tp);
        return false;
    }

    /** The glyphs sorted into sets that run the same way, in order of angle and then as drawn. */
    private static List<List<TextPosition>> byAngle(List<TextPosition> glyphs) {
        glyphs.sort(Comparator.comparingDouble(SlantedText::angleOf));
        List<List<TextPosition>> groups = new ArrayList<>();
        for (int from = 0, to; from < glyphs.size(); from = to) {
            double limit = angleOf(glyphs.get(from)) + Math.toRadians(SAME_ANGLE_DEGREES);
            to = from + 1;
            while (to < glyphs.size() && angleOf(glyphs.get(to)) <= limit) {
                to++;
            }
            groups.add(glyphs.subList(from, to));
        }
        return groups;
    }

    /** Removes the glyphs of slanted lines, returning those of each angle, in order of angle. */
    private static List<List<TextPosition>> takeFrom(List<List<TextPosition>> articles) {
        List<TextPosition> tilted = new ArrayList<>();
        for (List<TextPosition> article : articles) {
            for (TextPosition tp : article) {
                if (isTilted(tp)) {
                    tilted.add(tp);
                }
            }
        }
        List<List<TextPosition>> taken = new ArrayList<>();
        Set<TextPosition> remove = Collections.newSetFromMap(new IdentityHashMap<>());
        for (List<TextPosition> group : byAngle(tilted)) {
            List<TextPosition> lines = onSlantedLines(group);
            if (!lines.isEmpty()) {
                taken.add(lines);
                remove.addAll(lines);
            }
        }
        if (!remove.isEmpty()) {
            articles.forEach(article -> article.removeIf(remove::contains));
        }
        return taken;
    }

    /** Of glyphs at one angle, those in lines that run at that angle too. */
    private static List<TextPosition> onSlantedLines(List<TextPosition> glyphs) {
        double angle = angleOf(glyphs.get(glyphs.size() / 2));
        double level = Math.rint(angle / (Math.PI / 2)) * (Math.PI / 2);
        double tilt = Math.max(Math.abs(Math.sin(angle - level)), 0.01);
        double reach = Math.max(MIN_REACH_EMS, DRIFT_EMS / tilt);
        Baselines slanted = new Baselines(glyphs, angle, reach);
        Baselines straight = new Baselines(glyphs, level, reach);
        List<TextPosition> lines = new ArrayList<>();
        for (TextPosition tp : glyphs) {
            if (slanted.near(tp) > straight.near(tp)) {
                lines.add(tp);
            }
        }
        return lines.size() >= MOSTLY * glyphs.size() ? new ArrayList<>(glyphs) : lines;
    }

    /** Glyphs sorted by the baseline they would be on if lines ran at one angle. */
    private static final class Baselines {
        /** Glyphs of very different sizes are not compared: a baseline is as thick as its text is large. */
        private record Key(int size, long baseline) {}

        private final double angle;
        private final double reachEms;
        private final Map<Key, float[]> places = new HashMap<>();

        Baselines(List<TextPosition> glyphs, double angle, double reachEms) {
            this.angle = angle;
            this.reachEms = reachEms;
            Map<Key, List<Float>> found = new HashMap<>();
            for (TextPosition tp : glyphs) {
                if (tp.getUnicode() != null && !tp.getUnicode().isBlank()) {
                    found.computeIfAbsent(new Key(sizeClass(tp), (long) Math.floor(baseline(tp))),
                            k -> new ArrayList<>()).add((float) along(tp, angle));
                }
            }
            found.forEach((key, values) -> {
                float[] sorted = new float[values.size()];
                for (int i = 0; i < sorted.length; i++) {
                    sorted[i] = values.get(i);
                }
                Arrays.sort(sorted);
                places.put(key, sorted);
            });
        }

        /** How many glyphs are close by on the same baseline. */
        int near(TextPosition tp) {
            double baseline = baseline(tp);
            long own = (long) Math.floor(baseline);
            long beside = baseline - own < 0.5 ? own - 1 : own + 1;
            return near(tp, own) + near(tp, beside);
        }

        private int near(TextPosition tp, long baseline) {
            float[] sorted = places.get(new Key(sizeClass(tp), baseline));
            if (sorted == null) {
                return 0;
            }
            float at = (float) along(tp, angle);
            float reach = (float) (reachEms * em(tp));
            return firstPast(sorted, at + reach) - firstPast(sorted, at - reach);
        }

        private static int firstPast(float[] sorted, float value) {
            int low = 0;
            int high = sorted.length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (sorted[middle] > value) {
                    high = middle;
                } else {
                    low = middle + 1;
                }
            }
            return low;
        }

        /** The baseline's place across the lines, in units of a baseline's thickness. */
        private double baseline(TextPosition tp) {
            Matrix m = tp.getTextMatrix();
            return (m.getTranslateY() * Math.cos(angle) - m.getTranslateX() * Math.sin(angle))
                    / (BASELINE_EMS * em(tp));
        }

        private static int sizeClass(TextPosition tp) {
            return (int) Math.rint(Math.log(Math.max(tp.getYScale(), 0.1f)) / Math.log(2));
        }

        private static float em(TextPosition tp) {
            return (float) Math.pow(2, sizeClass(tp));
        }
    }

    private static boolean isTilted(TextPosition tp) {
        double quarter = Math.PI / 2;
        double angle = angleOf(tp);
        return Math.abs(angle - Math.rint(angle / quarter) * quarter) > Math.toRadians(LEVEL_WITHIN_DEGREES)
                && isPlaced(tp);
    }

    private static boolean isPlaced(TextPosition tp) {
        Matrix m = tp.getTextMatrix();
        return Float.isFinite(m.getTranslateX()) && Float.isFinite(m.getTranslateY());
    }

    /** The direction the text runs in on the page, anticlockwise from left to right. */
    private static double angleOf(TextPosition tp) {
        Matrix m = tp.getTextMatrix();
        double angle = Math.atan2(m.getShearY(), m.getScaleX());
        return Double.isFinite(angle) ? angle : 0;
    }

    private static double along(TextPosition tp, double angle) {
        Matrix m = tp.getTextMatrix();
        return m.getTranslateX() * Math.cos(angle) + m.getTranslateY() * Math.sin(angle);
    }

    /** The same glyph on a page turned so that its line is level. */
    private static TextPosition levelled(TextPosition tp, double angle) {
        Matrix m = tp.getTextMatrix();
        float x = (float) along(tp, angle);
        float y = (float) (m.getTranslateY() * Math.cos(angle) - m.getTranslateX() * Math.sin(angle));
        float width = widthOf(tp);
        return new TextPosition(0, tp.getPageWidth(), tp.getPageHeight(),
                new Matrix(tp.getXScale(), 0, 0, tp.getYScale(), x, y), x + width, y, tp.getHeight(), width,
                tp.getWidthOfSpace(), tp.getUnicode(), tp.getCharacterCodes(), tp.getFont(),
                tp.getFontSize(), Math.round(tp.getFontSizeInPt()));
    }
}
