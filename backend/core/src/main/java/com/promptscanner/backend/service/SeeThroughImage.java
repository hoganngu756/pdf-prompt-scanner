package com.promptscanner.backend.service;

import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.util.ArrayList;
import java.util.List;

/**
 * The ways an image that is partly see-through has to be looked at to read all of it.
 *
 * OCR ignores how see-through a pixel is, and the empty parts of an image are
 * usually stored as black, so black letters on nothing came out black on black:
 * the page showed an instruction, and the scan called it clean. What is behind
 * the image is not known here, so it is put on white, which shows dark letters,
 * and on black, which shows light ones. It is also taken with nothing see-through,
 * as software that pulls the images out of a PDF may do.
 *
 * Reading takes time, and most such images are a solid picture with a clear margin,
 * which reads the same each way. So a view is only added for what looks like
 * lettering that the others would not show: rows of pixels that change many times.
 */
final class SeeThroughImage {

    /** Levels, or steps in how solid, between two neighbours that make an edge. */
    private static final int MIN_EDGE = 48;
    /** The two sides of a solid picture, each blurred over two pixels, make four in a row. A few letters make more. */
    private static final int MAX_EDGES_OF_A_PICTURE = 4;
    /** Rows with that many edges for it to be lettering. Letters lower than this cannot be read. */
    private static final int MIN_LETTER_ROWS = 5;

    private SeeThroughImage() {}

    /** Works out a grey level from a pixel's own level and how solid it is, both 0 to 255. */
    private interface View {
        int level(int own, int solid);
    }

    private static final View ON_WHITE = (own, solid) -> 255 + (own - 255) * solid / 255;
    private static final View ON_BLACK = (own, solid) -> own * solid / 255;
    private static final View SOLID = (own, solid) -> own;

    /** The image itself if none of it is see-through; else as many views as it takes, or none if it is blank. */
    static List<BufferedImage> views(BufferedImage image) {
        if (!image.getColorModel().hasAlpha()) {
            return List.of(image);
        }
        Contents found = new Contents();
        forEachRow(image, (y, row) -> found.add(row));
        if (!found.seeThrough) {
            return List.of(image);
        }
        List<View> views = new ArrayList<>();
        if (found.darkRows >= MIN_LETTER_ROWS) {
            views.add(ON_WHITE);
        }
        if (found.lightRows >= MIN_LETTER_ROWS) {
            views.add(ON_BLACK);
        }
        if (views.isEmpty() && (found.onWhite.isVaried() || found.onBlack.isVaried())) {
            views.add(found.onWhite.isVaried() ? ON_WHITE : ON_BLACK);
        }
        if (found.hiddenRows >= MIN_LETTER_ROWS) {
            views.add(SOLID);
        }
        return views.stream().map(view -> draw(image, view)).toList();
    }

    private static final class Range {
        private int low = 255;
        private int high;

        void add(int level) {
            low = Math.min(low, level);
            high = Math.max(high, level);
        }

        boolean isVaried() {
            return high > low;
        }
    }

    /** What the rows of an image hold, from how each pixel differs from the one before. */
    private static final class Contents {
        final Range onWhite = new Range();
        final Range onBlack = new Range();
        boolean seeThrough;
        /** Rows with dark lettering against a see-through part. */
        int darkRows;
        int lightRows;
        /** Rows with lettering too see-through to show on either. */
        int hiddenRows;

        void add(int[] row) {
            int dark = 0;
            int light = 0;
            int hidden = 0;
            int lastOwn = grey(row[0]);
            int lastSolid = row[0] >>> 24;
            for (int pixel : row) {
                int own = grey(pixel);
                int solid = pixel >>> 24;
                seeThrough |= solid < 255;
                onWhite.add(ON_WHITE.level(own, solid));
                onBlack.add(ON_BLACK.level(own, solid));
                if (Math.abs(solid - lastSolid) >= MIN_EDGE) {
                    if ((solid > lastSolid ? own : lastOwn) < 128) {
                        dark++;
                    } else {
                        light++;
                    }
                } else if (Math.abs(own - lastOwn) >= MIN_EDGE
                        && !isEdge(ON_WHITE, own, solid, lastOwn, lastSolid)
                        && !isEdge(ON_BLACK, own, solid, lastOwn, lastSolid)) {
                    hidden++;
                }
                lastOwn = own;
                lastSolid = solid;
            }
            darkRows += dark > MAX_EDGES_OF_A_PICTURE ? 1 : 0;
            lightRows += light > MAX_EDGES_OF_A_PICTURE ? 1 : 0;
            hiddenRows += hidden > MAX_EDGES_OF_A_PICTURE ? 1 : 0;
        }

        private static boolean isEdge(View view, int own, int solid, int lastOwn, int lastSolid) {
            return Math.abs(view.level(own, solid) - view.level(lastOwn, lastSolid)) >= MIN_EDGE;
        }
    }

    private interface RowReader {
        void read(int y, int[] row);
    }

    /** By the row, as a copy of the whole image would take as much memory again. */
    private static void forEachRow(BufferedImage image, RowReader reader) {
        int[] row = new int[image.getWidth()];
        for (int y = 0; y < image.getHeight(); y++) {
            image.getRGB(0, y, row.length, 1, row, 0, row.length);
            reader.read(y, row);
        }
    }

    private static BufferedImage draw(BufferedImage image, View view) {
        BufferedImage drawn = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
        WritableRaster pixels = drawn.getRaster();
        byte[] levels = new byte[image.getWidth()];
        forEachRow(image, (y, row) -> {
            for (int x = 0; x < row.length; x++) {
                levels[x] = (byte) view.level(grey(row[x]), row[x] >>> 24);
            }
            pixels.setDataElements(0, y, levels.length, 1, levels);
        });
        return drawn;
    }

    private static int grey(int pixel) {
        return ((pixel >> 16 & 0xFF) * 299 + (pixel >> 8 & 0xFF) * 587 + (pixel & 0xFF) * 114) / 1000;
    }
}
