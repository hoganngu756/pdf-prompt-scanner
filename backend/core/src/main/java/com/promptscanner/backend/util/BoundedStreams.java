package com.promptscanner.backend.util;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.pdmodel.common.PDStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;

/**
 * Reads the start of a PDF stream without ever holding more than a bounded amount
 * of it in memory.
 *
 * {@code COSStream.createInputStream()} decodes the whole stream before returning,
 * whatever the caller then reads from it. Deflate compresses a run of identical
 * bytes about 1000:1, so a 1 MB file can claim a gigabyte of metadata, and
 * decoding it was an OutOfMemoryError -- an Error, which unwinds past every
 * catch in the request path.
 *
 * Here each filter's output is cut off at the limit as it is produced, which
 * stops the decoder itself. That is sound for every filter in a chain: all of
 * them are streaming, so the first N bytes of an intermediate result yield the
 * first bytes of the final one.
 */
public final class BoundedStreams {

    private BoundedStreams() {}

    /**
     * The decoded contents of {@code stream}, truncated to at most {@code maxBytes}.
     * Ask for one byte more than needed to tell a stream that fits from one that
     * was cut.
     */
    public static byte[] readDecoded(COSStream stream, int maxBytes) throws IOException {
        List<COSName> filters = new PDStream(stream).getFilters();
        byte[] data = raw(stream);
        for (int i = 0; i < filters.size(); i++) {
            LimitedSink sink = new LimitedSink(maxBytes, true);
            decode(stream, filters.get(i), i, data, sink);
            data = sink.toByteArray();
        }
        return data.length <= maxBytes ? data : Arrays.copyOf(data, maxBytes);
    }

    /**
     * How many bytes {@code stream} decodes to, worked out without keeping them, or
     * {@code maxBytes + 1} for any number above {@code maxBytes}.
     */
    public static int decodedSize(COSStream stream, int maxBytes) throws IOException {
        List<COSName> filters = new PDStream(stream).getFilters();
        byte[] data = raw(stream);
        for (int i = 0; i < filters.size(); i++) {
            boolean last = i == filters.size() - 1;
            LimitedSink sink = new LimitedSink(maxBytes, !last);
            decode(stream, filters.get(i), i, data, sink);
            if (last || sink.limitReached) {
                return sink.limitReached ? maxBytes + 1 : sink.size;
            }
            data = sink.toByteArray();
        }
        return Math.min(data.length, maxBytes + 1);
    }

    /** The bytes as they are in the file. They are part of the upload, so already bounded by it. */
    private static byte[] raw(COSStream stream) throws IOException {
        try (InputStream raw = stream.createRawInputStream()) {
            return raw.readAllBytes();
        }
    }

    private static void decode(COSStream stream, COSName name, int index, byte[] data, LimitedSink sink)
            throws IOException {
        Filter filter = FilterFactory.INSTANCE.getFilter(name);
        try (InputStream in = new ByteArrayInputStream(data)) {
            filter.decode(in, sink, stream, index);
        } catch (IOException e) {
            // Hitting the limit is the point, not a failure: the prefix
            // collected so far is exactly what was asked for. A decoder may
            // wrap the exception, so the sink's own flag is what is trusted.
            if (!sink.limitReached) {
                throw e;
            }
        }
    }

    /** Takes output up to a limit, then refuses more so the decoder stops. */
    private static final class LimitedSink extends OutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final int limit;
        private final boolean keep;
        private int size;
        boolean limitReached;

        LimitedSink(int limit, boolean keep) {
            this.limit = limit;
            this.keep = keep;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int taken = Math.min(len, limit - size);
            if (keep) {
                buffer.write(b, off, taken);
            }
            size += taken;
            if (taken < len) {
                limitReached = true;
                throw new IOException("decoded size limit reached");
            }
        }

        byte[] toByteArray() {
            return buffer.toByteArray();
        }
    }
}
