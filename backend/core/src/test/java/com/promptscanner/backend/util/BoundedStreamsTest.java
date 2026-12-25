package com.promptscanner.backend.util;

import com.sun.management.ThreadMXBean;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

public class BoundedStreamsTest {

    /** A stream that inflates to {@code megabytes} MB of the given byte. */
    public static COSStream deflatedRun(long megabytes, byte fill) throws IOException {
        COSStream stream = new COSStream();
        try (OutputStream out = stream.createRawOutputStream();
             DeflaterOutputStream z = new DeflaterOutputStream(out, new Deflater(9))) {
            byte[] block = new byte[1 << 20];
            Arrays.fill(block, fill);
            for (long i = 0; i < megabytes; i++) {
                z.write(block);
            }
        }
        stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
        return stream;
    }

    private static long allocatedBytes() {
        return ((ThreadMXBean) ManagementFactory.getThreadMXBean())
                .getThreadAllocatedBytes(Thread.currentThread().threadId());
    }

    @Test
    void readsAnUnfilteredStreamUpToTheLimit() throws IOException {
        COSStream stream = new COSStream();
        try (OutputStream out = stream.createRawOutputStream()) {
            out.write("hello world".getBytes(StandardCharsets.US_ASCII));
        }

        assertEquals("hello world", new String(BoundedStreams.readDecoded(stream, 100), StandardCharsets.US_ASCII));
        assertEquals("hello", new String(BoundedStreams.readDecoded(stream, 5), StandardCharsets.US_ASCII));
    }

    @Test
    void decodesAFlateStreamThatFits() throws IOException {
        COSStream stream = deflatedRun(1, (byte) 'a');

        byte[] bytes = BoundedStreams.readDecoded(stream, 2 << 20);

        assertEquals(1 << 20, bytes.length);
        assertEquals('a', bytes[bytes.length - 1]);
    }

    @Test
    void cutsADecompressionBombAtTheLimitWithoutDecodingIt() throws IOException {
        COSStream bomb = deflatedRun(400, (byte) ' ');

        long before = allocatedBytes();
        byte[] bytes = BoundedStreams.readDecoded(bomb, 1000);
        long allocated = allocatedBytes() - before;

        assertEquals(1000, bytes.length);
        // Eager decoding of 400 MB allocates at least that; the bounded read stays tiny.
        assertTrue(allocated < 32L << 20, "allocated " + allocated + " bytes");
    }

    @Test
    void boundsEveryStageOfAFilterChain() throws IOException {
        // Inflates to 200 MB of "0" characters, which ASCIIHexDecode would turn into
        // another 100 MB: both stages must be cut, not just the last.
        COSStream bomb = deflatedRun(200, (byte) '0');
        COSArray filters = new COSArray();
        filters.add(COSName.FLATE_DECODE);
        filters.add(COSName.ASCII_HEX_DECODE);
        bomb.setItem(COSName.FILTER, filters);

        long before = allocatedBytes();
        byte[] bytes = BoundedStreams.readDecoded(bomb, 1000);
        long allocated = allocatedBytes() - before;

        assertEquals(500, bytes.length, "1000 hex digits decode to 500 bytes");
        assertTrue(allocated < 32L << 20, "allocated " + allocated + " bytes");
    }

    @Test
    void propagatesGenuineDecodeFailures() throws IOException {
        COSStream stream = new COSStream();
        try (OutputStream out = stream.createRawOutputStream()) {
            out.write(1);
        }
        stream.setItem(COSName.FILTER, COSName.getPDFName("NoSuchFilter"));

        assertThrows(IOException.class, () -> BoundedStreams.readDecoded(stream, 100));
    }

    @Test
    void measuresAStreamWithoutKeepingIt() throws IOException {
        COSStream stream = deflatedRun(30, (byte) 0);
        long before = allocatedBytes();

        assertEquals(30 << 20, BoundedStreams.decodedSize(stream, 40 << 20));
        assertEquals((10 << 20) + 1, BoundedStreams.decodedSize(stream, 10 << 20));
        assertTrue(allocatedBytes() - before < 10 << 20);
    }

    @Test
    void theLimitOnUnpackingCoversEveryFilterPdfBoxHas() throws Exception {
        UnpackLimit.install();
        UnpackLimit.startScan();
        COSStream small = deflatedRun(20, (byte) 0);
        COSStream big = deflatedRun(60, (byte) 0);

        assertEquals(20 << 20, small.createInputStream().readAllBytes().length);
        assertFalse(UnpackLimit.wasReached());
        assertThrows(IOException.class, big::createInputStream);
        assertTrue(UnpackLimit.wasReached());
        for (String name : new String[] {"FlateDecode", "LZWDecode", "ASCIIHexDecode", "ASCII85Decode",
                "RunLengthDecode", "CCITTFaxDecode", "DCTDecode", "JPXDecode", "JBIG2Decode", "Crypt"}) {
            assertEquals("Limited", org.apache.pdfbox.filter.FilterFactory.INSTANCE
                    .getFilter(name).getClass().getSimpleName(), name);
        }
        UnpackLimit.startScan();
    }
}
