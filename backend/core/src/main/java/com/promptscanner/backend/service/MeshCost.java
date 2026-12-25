package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShading;
import org.apache.pdfbox.util.Matrix;

import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Works out whether a mesh of coloured triangles or patches needs too much memory
 * to draw.
 *
 * PDFBox keeps every triangle of a mesh, and for each that is squashed into a
 * line, every pixel along it, on the page or not. It also divides each patch into
 * up to 512 triangles. So a few kilobytes of corners could fill the heap.
 */
final class MeshCost {

    /** Pixels, or as much memory in triangles, that one mesh may hold: about 60 MB. */
    private static final double MAX_PIXELS = 1_000_000;

    /** The memory of one triangle, in pixels. */
    private static final int TRIANGLE = 6;

    /** Triangles PDFBox may divide a patch into, and rows of them. */
    private static final int PATCH_TRIANGLES = 512;
    private static final int PATCH_ROWS = 32;

    /** Pixels between corners that PDFBox may take for one. */
    private static final double SAME_PLACE = 0.01;

    private static final COSName VERTICES_PER_ROW = COSName.getPDFName("VerticesPerRow");

    private final Matrix toPage;
    private final double scale;
    private final int bitsPerPlace;
    private final int bitsPerColour;
    private final float[] decode;
    private double cost;

    private MeshCost(COSStream mesh, int colours, Matrix toPage, double scale) {
        this.toPage = toPage;
        this.scale = scale;
        this.bitsPerPlace = mesh.getInt(COSName.BITS_PER_COORDINATE);
        this.bitsPerColour = colours * mesh.getInt(COSName.BITS_PER_COMPONENT);
        COSArray ranges = mesh.getCOSArray(COSName.DECODE);
        this.decode = new float[4];
        for (int i = 0; i < 4; i++) {
            COSBase value = ranges == null || i >= ranges.size() ? null : ranges.getObject(i);
            decode[i] = value instanceof COSNumber number ? number.floatValue() : 0;
        }
    }

    /** @param pixelsPerPoint the resolution the page is being drawn at */
    static boolean exceeds(PDShading shading, Matrix toPage, double pixelsPerPoint) throws IOException {
        int type = shading.getShadingType();
        if (type < PDShading.SHADING_TYPE4 || !(shading.getCOSObject() instanceof COSStream mesh)) {
            return false;
        }
        // A function takes one number and gives the colour
        int colours = shading.getFunction() != null ? 1 : shading.getColorSpace().getNumberOfComponents();
        MeshCost cost = new MeshCost(mesh, colours, toPage, pixelsPerPoint);
        try (ImageInputStream in = new MemoryCacheImageInputStream(mesh.createInputStream())) {
            int bitsPerFlag = mesh.getInt(COSName.BITS_PER_FLAG);
            switch (type) {
                case PDShading.SHADING_TYPE4 -> cost.addTriangles(in, bitsPerFlag);
                case PDShading.SHADING_TYPE5 -> cost.addRows(in, mesh.getInt(VERTICES_PER_ROW));
                case PDShading.SHADING_TYPE6 -> cost.addPatches(in, bitsPerFlag, 12);
                default -> cost.addPatches(in, bitsPerFlag, 16);
            }
        } catch (IOException | IllegalArgumentException e) {
            // The end of the data, or settings PDFBox cannot use either
        }
        return cost.isTooMuch();
    }

    private boolean isTooMuch() {
        // Written so that a place too far away to be a number counts as too much
        return !(cost <= MAX_PIXELS);
    }

    private void addTriangles(ImageInputStream in, int bitsPerFlag) throws IOException {
        Point2D a = null;
        Point2D b = null;
        Point2D c = null;
        while (!isTooMuch()) {
            int flag = (int) in.readBits(bitsPerFlag) & 3;
            if (flag == 0 || c == null) {
                a = corner(in);
                in.readBits(bitsPerFlag);
                b = corner(in);
                in.readBits(bitsPerFlag);
            } else {
                a = flag == 1 ? b : a;
                b = c;
            }
            c = corner(in);
            addTriangle(a, b, c);
        }
    }

    private void addRows(ImageInputStream in, int perRow) throws IOException {
        List<Point2D> corners = new ArrayList<>();
        while (!isTooMuch() && perRow > 1) {
            corners.add(corner(in));
            cost += 1;
            int last = corners.size() - 1;
            if (last >= perRow && last % perRow > 0) {
                Point2D left = corners.get(last - 1);
                Point2D above = corners.get(last - perRow);
                addTriangle(corners.get(last - perRow - 1), above, left);
                addTriangle(above, left, corners.get(last));
            }
        }
    }

    private void addPatches(ImageInputStream in, int bitsPerFlag, int places) throws IOException {
        Point2D[] patch = new Point2D[places];
        boolean first = true;
        while (!isTooMuch()) {
            int flag = (int) in.readBits(bitsPerFlag) & 3;
            boolean joined = flag != 0 && !first;
            if (joined) {
                // It shares an edge with the last: the same four places, in order
                Point2D[] last = patch.clone();
                for (int i = 0; i < 4; i++) {
                    patch[i] = last[(flag * 3 + i) % 12];
                }
            }
            for (int i = joined ? 4 : 0; i < places; i++) {
                patch[i] = place(in);
            }
            skip(in, (joined ? 2L : 4L) * bitsPerColour);
            addPatch(patch);
            first = false;
        }
    }

    private void addTriangle(Point2D a, Point2D b, Point2D c) {
        cost += TRIANGLE;
        double length = Math.max(length(a, b), Math.max(length(b, c), length(a, c)));
        if (isSame(a, b) || isSame(b, c) || isSame(a, c)) {
            cost += length;
        } else if (!(length <= MAX_PIXELS)) {
            // Its edges are kept only while it is drawn, but one can be endless
            cost += length;
        }
    }

    private void addPatch(Point2D[] patch) {
        double length = 0;
        for (Point2D place : patch) {
            length = Math.max(length, 2 * length(patch[0], place));
        }
        // PDFBox divides a small patch less, unless its edges are curved
        cost += length < 200 && hasStraightEdges(patch) ? 8 * TRIANGLE : PATCH_TRIANGLES * TRIANGLE;
        int squashed = 0;
        for (int i = 0; i < 12; i += 3) {
            squashed += isSame(patch[i], patch[(i + 3) % 12]) ? 1 : 0;
        }
        if (squashed > 0) {
            cost += length * (squashed > 1 ? PATCH_ROWS : 2);
        } else if (!(length <= MAX_PIXELS)) {
            cost += length;
        }
    }

    private static boolean hasStraightEdges(Point2D[] patch) {
        for (int i = 0; i < 12; i += 3) {
            Point2D from = patch[i];
            Point2D to = patch[(i + 3) % 12];
            for (int j = 1; j < 3; j++) {
                if (java.awt.geom.Line2D.ptLineDist(from.getX(), from.getY(), to.getX(), to.getY(),
                        patch[i + j].getX(), patch[i + j].getY()) > SAME_PLACE) {
                    return false;
                }
            }
        }
        return true;
    }

    /** As far as PDFBox walks from one to the other, a pixel at a time. */
    private static double length(Point2D a, Point2D b) {
        return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getY() - b.getY()));
    }

    private static boolean isSame(Point2D a, Point2D b) {
        return length(a, b) < SAME_PLACE;
    }

    /** A place with a colour, which together fill whole bytes. */
    private Point2D corner(ImageInputStream in) throws IOException {
        Point2D place = place(in);
        skip(in, bitsPerColour);
        if (in.getBitOffset() != 0) {
            in.readBits(8 - in.getBitOffset());
        }
        return place;
    }

    private Point2D place(ImageInputStream in) throws IOException {
        double most = Math.pow(2, bitsPerPlace) - 1;
        double x = decode[0] + in.readBits(bitsPerPlace) * (double) (decode[1] - decode[0]) / most;
        double y = decode[2] + in.readBits(bitsPerPlace) * (double) (decode[3] - decode[2]) / most;
        Point2D place = toPage.transformPoint((float) x, (float) y);
        return new Point2D.Double(place.getX() * scale, place.getY() * scale);
    }

    private static void skip(ImageInputStream in, long bits) throws IOException {
        for (long left = bits; left > 0; left -= 64) {
            in.readBits((int) Math.min(64, left));
        }
    }
}
