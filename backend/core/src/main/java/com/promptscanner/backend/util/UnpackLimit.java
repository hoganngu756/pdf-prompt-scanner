package com.promptscanner.backend.util;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.filter.DecodeOptions;
import org.apache.pdfbox.filter.DecodeResult;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Stops PDFBox from unpacking any one stream of a file beyond a limit.
 *
 * PDFBox unpacks a stream into memory in full before anyone sees how big it is,
 * and deflate packs a run of identical bytes 1000:1, so a 1.5 MB file could ask
 * for a gigabyte. It does so for fonts, forms and images, and even to find its
 * way around a file while opening it, before there is anything to check first.
 * The one thing they all go through is the filter that unpacks them, so each of
 * PDFBox's filters is wrapped in one that counts. A JPEG that would take too long
 * to draw is refused there too (see {@link JpegHeaders}).
 *
 * PDFBox has no setting for this, and its table of filters is private, hence the
 * reflection. If a new version moves the table, the server does not start, and
 * the tests fail, rather than it running without the limit.
 */
public final class UnpackLimit {

    /**
     * Bytes one stream may unpack to: enough for the largest image that is read,
     * ten megapixels in four colours.
     */
    public static final int MAX_BYTES = 48 << 20;

    /**
     * For a stream of objects, or the list of where they are: PDFBox turns each
     * few bytes into an object many times the size. Real ones reach 300 KB.
     */
    private static final int MAX_OBJECT_BYTES = 4 << 20;

    /** Whether a stream was cut or refused since the scan on this thread began. */
    private static final ThreadLocal<Boolean> REACHED = ThreadLocal.withInitial(() -> false);

    private UnpackLimit() {}

    /** Puts the limit in place, for the whole process. Doing so again changes nothing. */
    public static synchronized void install() {
        try {
            Field table = FilterFactory.class.getDeclaredField("filters");
            table.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<COSName, Filter> filters = (Map<COSName, Filter>) table.get(FilterFactory.INSTANCE);
            // A filter goes by two names, and PDFBox compares them to spot one listed twice
            Map<Filter, Filter> limited = new IdentityHashMap<>();
            filters.replaceAll((name, filter) -> filter instanceof Limited ? filter
                    : limited.computeIfAbsent(filter, wrapped -> new Limited(wrapped, name)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("This version of PDFBox keeps its filters elsewhere, "
                    + "so the limit on unpacking can't be put in place", e);
        }
    }

    /** Forgets what earlier scans on this thread ran into. */
    public static void startScan() {
        REACHED.set(false);
    }

    /** Whether anything in the file being scanned on this thread was too big or too slow to unpack. */
    public static boolean wasReached() {
        return REACHED.get();
    }

    private static final class Limited extends Filter {
        private static final Set<String> FAX = Set.of("CCITTFaxDecode", "CCF");
        private static final Set<String> PICTURE = Set.of("DCTDecode", "DCT", "JPXDecode");

        private final Filter filter;
        private final String name;

        Limited(Filter filter, COSName name) {
            this.filter = filter;
            this.name = name.getName();
        }

        @Override
        public DecodeResult decode(InputStream encoded, OutputStream decoded, COSDictionary parameters, int index)
                throws IOException {
            InputStream checked = checkDeclaredSize(encoded, parameters, index);
            return filter.decode(checked, new Counted(decoded, limitFor(parameters)), parameters, index);
        }

        @Override
        public DecodeResult decode(InputStream encoded, OutputStream decoded, COSDictionary parameters, int index,
                                   DecodeOptions options) throws IOException {
            InputStream checked = checkDeclaredSize(encoded, parameters, index);
            return filter.decode(checked, new Counted(decoded, limitFor(parameters)), parameters, index, options);
        }

        private static int limitFor(COSDictionary stream) {
            boolean objects = stream.containsKey(COSName.FIRST) && stream.containsKey(COSName.N);
            return objects || stream.containsKey(COSName.W) ? MAX_OBJECT_BYTES : MAX_BYTES;
        }

        /** Images are given all the room they say they need before any of it is written. */
        private InputStream checkDeclaredSize(InputStream encoded, COSDictionary stream, int index)
                throws IOException {
            if (FAX.contains(name)) {
                COSDictionary fax = getDecodeParams(stream, index);
                long rows = Math.max(fax.getInt(COSName.ROWS, 0), stream.getInt(COSName.HEIGHT, COSName.H, 0));
                check(fax.getInt(COSName.COLUMNS, 1728) / 8L * rows);
            } else if (PICTURE.contains(name)) {
                byte[] picture = encoded.readAllBytes();
                check(4 * pixels(picture));
                JpegHeaders jpeg = JpegHeaders.of(name.startsWith("DCT") ? picture : new byte[0]);
                check(4 * jpeg.pixels());
                if (jpeg.isTooSlow()) {
                    REACHED.set(true);
                    throw new IOException("a JPEG draws itself too many times");
                }
                return new ByteArrayInputStream(picture);
            }
            return encoded;
        }

        private static long pixels(byte[] picture) {
            try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(picture))) {
                Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
                if (!readers.hasNext()) {
                    return 0;
                }
                ImageReader reader = readers.next();
                try {
                    reader.setInput(in, true, true);
                    return (long) reader.getWidth(0) * reader.getHeight(0);
                } finally {
                    reader.dispose();
                }
            } catch (IOException | RuntimeException e) {
                // Damaged: PDFBox finds that out for itself
                return 0;
            }
        }

        private static void check(long bytes) throws IOException {
            if (bytes > MAX_BYTES) {
                throw tooLong(MAX_BYTES);
            }
        }

        @Override
        protected void encode(InputStream input, OutputStream encoded, COSDictionary parameters) throws IOException {
            filter.encode(input, encoded, parameters, 0);
        }
    }

    private static final class Counted extends FilterOutputStream {
        private final int limit;
        private long written;

        Counted(OutputStream out, int limit) {
            super(out);
            this.limit = limit;
        }

        @Override
        public void write(int b) throws IOException {
            count(1);
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            count(len);
            out.write(b, off, len);
        }

        private void count(int bytes) throws IOException {
            written += bytes;
            if (written > limit) {
                throw tooLong(limit);
            }
        }
    }

    private static IOException tooLong(int limit) {
        REACHED.set(true);
        return new IOException("a stream unpacks to more than " + (limit >> 20) + " MB");
    }
}
