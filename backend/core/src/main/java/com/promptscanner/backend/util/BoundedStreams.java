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
        byte[] data;
        // The raw bytes are part of the upload, so they are already bounded by it.
        try (InputStream raw = stream.createRawInputStream()) {
            data = raw.readAllBytes();
        }
        List<COSName> filters = new PDStream(stream).getFilters();
        if (filters.isEmpty()) {
            return data.length <= maxBytes ? data : Arrays.copyOf(data, maxBytes);
        }
        for (int i = 0; i < filters.size(); i++) {
            Filter filter = FilterFactory.INSTANCE.getFilter(filters.get(i));
            LimitedSink sink = new LimitedSink(maxBytes);
            try (InputStream in = new ByteArrayInputStream(data)) {
                filter.decode(in, sink, stream, i);
            } catch (IOException e) {
                // Hitting the limit is the point, not a failure: the prefix
                // collected so far is exactly what was asked for. A decoder may
                // wrap the exception, so the sink's own flag is what is trusted.
                if (!sink.limitReached) {
                    throw e;
                }
            }
            data = sink.toByteArray();
        }
        return data;
    }

    /** Collects output up to a limit, then refuses more so the decoder stops. */
    private static final class LimitedSink extends OutputStream {
        private final ByteArrayOutputStream buffer;
        private final int limit;
        boolean limitReached;

        LimitedSink(int limit) {
            this.limit = limit;
            this.buffer = new ByteArrayOutputStream(Math.min(limit, 8192));
        }

        @Override
        public void write(int b) throws IOException {
            if (buffer.size() >= limit) {
                limitReached = true;
                throw new IOException("decoded size limit reached");
            }
            buffer.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int room = limit - buffer.size();
            if (len > room) {
                buffer.write(b, off, room);
                limitReached = true;
                throw new IOException("decoded size limit reached");
            }
            buffer.write(b, off, len);
        }

        byte[] toByteArray() {
            return buffer.toByteArray();
        }
    }
}
