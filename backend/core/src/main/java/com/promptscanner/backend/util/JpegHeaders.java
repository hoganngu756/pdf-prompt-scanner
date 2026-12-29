package com.promptscanner.backend.util;

/**
 * What decoding a JPEG will take, from its headers alone.
 *
 * A progressive JPEG is drawn in passes, each over every pixel. Ordinary ones make
 * about 10, but a file may list any number, and one that changes nothing takes a
 * hundred bytes or so: an 80 KB file could keep the scanner busy for 12 seconds.
 */
public final class JpegHeaders {

    /** Pixels drawn over all passes: about a second's work, and 30 passes over the largest image that is read. */
    private static final long MAX_PIXELS_DRAWN = 300_000_000L;

    private static final int END_OF_IMAGE = 0xD9;
    private static final int START_OF_PASS = 0xDA;

    private long pixels;
    private int passes;

    private JpegHeaders() {}

    /** Finds nothing in a file that is no JPEG. */
    public static JpegHeaders of(byte[] file) {
        JpegHeaders found = new JpegHeaders();
        int i = 0;
        while (i + 3 < file.length) {
            int marker = file[i + 1] & 0xFF;
            // A byte of the picture that happens to be FF is followed by 00, and FF may be repeated before a marker
            if (file[i] != (byte) 0xFF || marker == 0 || marker == 0xFF) {
                i++;
                continue;
            }
            if (marker == END_OF_IMAGE) {
                break;
            }
            if (marker == START_OF_PASS) {
                found.passes++;
            } else if (isSize(marker) && i + 8 < file.length) {
                found.pixels = Math.max(found.pixels, (long) number(file, i + 5) * number(file, i + 7));
            }
            // Skipped whole, as a thumbnail inside has headers of its own
            i += 2 + (hasLength(marker) ? Math.max(2, number(file, i + 2)) : 0);
        }
        return found;
    }

    public long pixels() {
        return pixels;
    }

    /** Whether decoding it would take far longer than its size suggests. */
    public boolean isTooSlow() {
        return pixels * passes > MAX_PIXELS_DRAWN;
    }

    /** C0 to CF, but for three that hold tables. */
    private static boolean isSize(int marker) {
        return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }

    /** All but the start of the file and the restart points between parts of a pass. */
    private static boolean hasLength(int marker) {
        return marker != 0x01 && (marker < 0xD0 || marker > 0xD8);
    }

    private static int number(byte[] file, int at) {
        return at + 1 < file.length ? (file[at] & 0xFF) << 8 | file[at + 1] & 0xFF : 0;
    }
}
