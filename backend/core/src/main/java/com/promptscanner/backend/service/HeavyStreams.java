package com.promptscanner.backend.service;

import com.promptscanner.backend.util.BoundedStreams;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadView;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Empties the streams that would take far more memory to use than to unpack.
 *
 * {@link com.promptscanner.backend.util.UnpackLimit} bounds what unpacking one
 * takes, but PDFBox then builds something bigger from some of them: an object
 * for every number a page lists before it draws anything, or an entry for each
 * of two billion characters that one line of a character map can name.
 */
final class HeavyStreams {

    /** One embedded font. Full Chinese and Japanese ones reach about 20 MB. */
    private static final int MAX_FONT_BYTES = 24 << 20;

    /** A page, or anything drawn on it. Real pages reach 1.5 MB, and drawings on them 5 MB. */
    private static final int MAX_DRAWING_BYTES = 40 << 20;

    /**
     * Content between one drawing command and the next, all of which PDFBox holds
     * at once. In real documents it stays under 2 KB.
     */
    static final int MAX_BYTES_PER_COMMAND = 1 << 20;

    private static final int MAX_CHARACTER_MAP_BYTES = 4 << 20;

    /** Which glyph each of 65,536 characters uses, at two bytes each. */
    private static final int MAX_GLYPH_MAP_BYTES = 1 << 17;

    private static final COSName CID_TO_GID_MAP = COSName.getPDFName("CIDToGIDMap");

    private final BooleanSupplier outOfTime;
    private final Set<COSBase> checked = Collections.newSetFromMap(new IdentityHashMap<>());
    private int emptied;

    private HeavyStreams(BooleanSupplier outOfTime) {
        this.outOfTime = outOfTime;
    }

    /**
     * Empties every such stream in the document.
     *
     * @param outOfTime ends the search; nothing may be drawn or read once it is true
     * @return how many were emptied. What they held is not part of the scan.
     */
    static int empty(PDDocument document, BooleanSupplier outOfTime) {
        HeavyStreams heavy = new HeavyStreams(outOfTime);
        for (PDPage page : document.getPages()) {
            if (outOfTime.getAsBoolean()) {
                break;
            }
            heavy.checkPage(page);
        }
        DrawnObjects.forEach(document, outOfTime, heavy::check);
        return heavy.emptied;
    }

    private void check(COSBase item) {
        if (!(item instanceof COSDictionary dictionary)) {
            return;
        }
        for (COSName key : List.of(COSName.FONT_FILE, COSName.FONT_FILE2, COSName.FONT_FILE3)) {
            limit(dictionary, key, MAX_FONT_BYTES);
        }
        limit(dictionary, CID_TO_GID_MAP, MAX_GLYPH_MAP_BYTES);
        checkCharacterMap(dictionary, COSName.TO_UNICODE);
        checkCharacterMap(dictionary, COSName.ENCODING);
        checkDrawings(dictionary.getDictionaryObject(COSName.CHAR_PROCS));
        if (dictionary.getDictionaryObject(COSName.AP) instanceof COSDictionary appearances) {
            // One drawing for each use, or one for each state of each use
            checkDrawings(appearances);
            appearances.getValues().forEach(states -> checkDrawings(resolve(states)));
        }
        if (dictionary instanceof COSStream stream && (dictionary.containsKey(COSName.PATTERN_TYPE)
                || COSName.FORM.equals(dictionary.getCOSName(COSName.SUBTYPE)))) {
            checkDrawing(stream);
        }
    }

    private static COSBase resolve(COSBase item) {
        return item instanceof COSObject reference ? reference.getObject() : item;
    }

    private void limit(COSDictionary dictionary, COSName key, int maxBytes) {
        if (dictionary.getDictionaryObject(key) instanceof COSStream stream && checked.add(stream)
                && isLongerThan(stream, maxBytes)) {
            empty(stream);
        }
    }

    private void checkCharacterMap(COSDictionary dictionary, COSName key) {
        if (!(dictionary.getDictionaryObject(key) instanceof COSStream stream) || !checked.add(stream)) {
            return;
        }
        try {
            byte[] map = BoundedStreams.readDecoded(stream, MAX_CHARACTER_MAP_BYTES + 1);
            if (map.length > MAX_CHARACTER_MAP_BYTES || CharacterMapSize.isTooLarge(map)) {
                empty(stream);
            }
        } catch (IOException e) {
            // Damaged: PDFBox cannot read it either
        }
    }

    // ---- Drawings ----

    private void checkDrawings(COSBase drawings) {
        if (drawings instanceof COSDictionary dictionary && !(drawings instanceof COSStream)) {
            for (COSBase drawing : dictionary.getValues()) {
                if (resolve(drawing) instanceof COSStream stream) {
                    checkDrawing(stream);
                }
            }
        }
    }

    private void checkDrawing(COSStream stream) {
        if (!outOfTime.getAsBoolean() && checked.add(stream) && isLongerThan(stream, MAX_BYTES_PER_COMMAND)
                && (isLongerThan(stream, MAX_DRAWING_BYTES) || hasLongCommand(stream::createView))) {
            empty(stream);
        }
    }

    /** The parts of a page's content are read as one, so a command can begin in one and end in another. */
    private void checkPage(PDPage page) {
        List<COSStream> parts = new ArrayList<>();
        COSBase contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        if (contents instanceof COSStream stream) {
            parts.add(stream);
        } else if (contents instanceof COSArray array) {
            for (int i = 0; i < array.size(); i++) {
                if (array.getObject(i) instanceof COSStream stream) {
                    parts.add(stream);
                }
            }
        }
        long size = 0;
        for (COSStream part : parts) {
            if (size > MAX_DRAWING_BYTES || outOfTime.getAsBoolean()) {
                break;
            }
            size += sizeOf(part, MAX_DRAWING_BYTES);
        }
        if (size > MAX_DRAWING_BYTES
                || size > MAX_BYTES_PER_COMMAND && hasLongCommand(page::getContentsForStreamParsing)) {
            parts.stream().filter(checked::add).forEach(this::empty);
        }
    }

    private interface Content {
        RandomAccessRead open() throws IOException;
    }

    /** Whether too much comes before any one drawing command, read just as PDFBox will read it. */
    private boolean hasLongCommand(Content content) {
        try (CommandLength length = new CommandLength(content.open())) {
            PDFStreamParser parser = new PDFStreamParser(new ParsedContent(length));
            Object token;
            while ((token = parser.parseNextToken()) != null) {
                if (token instanceof Operator) {
                    length.startCommand();
                    if (outOfTime.getAsBoolean()) {
                        return false;
                    }
                }
            }
            return false;
        } catch (CommandLength.TooLong e) {
            return true;
        } catch (IOException e) {
            // Damaged: PDFBox stops reading here too
            return false;
        }
    }

    /** The parser takes a page or the like, not a stream. */
    private static final class ParsedContent extends PDPage {
        private final RandomAccessRead content;

        ParsedContent(RandomAccessRead content) {
            this.content = content;
        }

        @Override
        public RandomAccessRead getContentsForStreamParsing() {
            return content;
        }
    }

    /** Passes on what is read until one command is too long. */
    private static final class CommandLength implements RandomAccessRead {

        /** Unchecked, so that the parser cannot take it for damage and carry on. */
        static final class TooLong extends RuntimeException {
            private TooLong() {
                super("too much content before a drawing command");
            }
        }

        private final RandomAccessRead content;
        private long commandStart;

        CommandLength(RandomAccessRead content) {
            this.content = content;
        }

        void startCommand() throws IOException {
            if (!content.isClosed()) {
                commandStart = content.getPosition();
            }
        }

        private int counted(int read) throws IOException {
            if (read >= 0 && content.getPosition() - commandStart > MAX_BYTES_PER_COMMAND) {
                throw new TooLong();
            }
            return read;
        }

        @Override
        public int read() throws IOException {
            return counted(content.read());
        }

        @Override
        public int read(byte[] b, int offset, int length) throws IOException {
            return counted(content.read(b, offset, length));
        }

        @Override
        public int peek() throws IOException {
            return content.peek();
        }

        @Override
        public void rewind(int bytes) throws IOException {
            content.rewind(bytes);
        }

        @Override
        public long getPosition() throws IOException {
            return content.getPosition();
        }

        @Override
        public void seek(long position) throws IOException {
            content.seek(position);
        }

        @Override
        public long length() throws IOException {
            return content.length();
        }

        @Override
        public boolean isClosed() {
            return content.isClosed();
        }

        @Override
        public boolean isEOF() throws IOException {
            return content.isEOF();
        }

        @Override
        public RandomAccessReadView createView(long start, long length) throws IOException {
            return content.createView(start, length);
        }

        @Override
        public void close() throws IOException {
            content.close();
        }
    }

    private static boolean isLongerThan(COSStream stream, int maxBytes) {
        return sizeOf(stream, maxBytes) > maxBytes;
    }

    private static int sizeOf(COSStream stream, int maxBytes) {
        try {
            return BoundedStreams.decodedSize(stream, maxBytes);
        } catch (IOException e) {
            // Damaged: PDFBox cannot read it either
            return 0;
        }
    }

    private void empty(COSStream stream) {
        try {
            stream.removeItem(COSName.FILTER);
            stream.removeItem(COSName.DECODE_PARMS);
            stream.createOutputStream().close();
            emptied++;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
