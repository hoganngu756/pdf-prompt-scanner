package com.promptscanner.backend.service;

/**
 * Works out how many characters a font's character map covers, without making it.
 *
 * A map gives ranges, such as {@code <0000> <FFFF> <0041>}, and PDFBox makes an
 * entry for every character in each. One line can name two billion, and nothing
 * can interrupt it. This reads the map the way its parser does, token by token,
 * so that no way of writing a range gets past; where the two could differ, this
 * counts more.
 */
final class CharacterMapSize {

    /** Three times what a font can hold, as ranges may overlap. */
    static final long MAX_CHARACTERS = 200_000;

    /** Lists within lists. A real map has one level. */
    private static final int MAX_DEPTH = 50;

    private enum Token { END, HEX, NAME, WORD, LIST_END, OTHER }

    private static final class TooDeep extends RuntimeException {
        private TooDeep() {
            super("lists nested too deep");
        }
    }

    private final byte[] map;
    private int at;

    /** The last HEX token as PDFBox turns it into a number, and the last WORD. */
    private int code;
    private String word;

    private CharacterMapSize(byte[] map) {
        this.map = map;
    }

    static boolean isTooLarge(byte[] map) {
        try {
            return new CharacterMapSize(map).count() > MAX_CHARACTERS;
        } catch (TooDeep e) {
            return true;
        }
    }

    private long count() {
        long characters = 0;
        Token token = next(0);
        while (token != Token.END && characters <= MAX_CHARACTERS) {
            if (token != Token.WORD || !word.equals("beginbfrange")) {
                token = next(0);
                continue;
            }
            // Threes of first, last and what they stand for, until any other word
            while ((token = next(0)) == Token.HEX && characters <= MAX_CHARACTERS) {
                int first = code;
                token = next(0);
                if (token != Token.HEX) {
                    break;
                }
                if (code >= first) {
                    characters += (long) code - first + 1;
                }
                next(0);
            }
        }
        return characters;
    }

    private int read() {
        return at < map.length ? map[at++] & 0xFF : -1;
    }

    private Token next(int depth) {
        if (depth > MAX_DEPTH) {
            throw new TooDeep();
        }
        int c = read();
        while (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            c = read();
        }
        switch (c) {
            case -1:
                return Token.END;
            case '%':
                skipPast('\r', '\n');
                return Token.OTHER;
            case '(':
                skipPast(')', ')');
                return Token.OTHER;
            case ']':
                return Token.LIST_END;
            case '[':
                Token item;
                do {
                    item = next(depth + 1);
                } while (item != Token.LIST_END && item != Token.END);
                return Token.OTHER;
            case '>':
                // The end of a dictionary takes two
                read();
                return Token.OTHER;
            case '<':
                return hexOrDictionary(depth);
            case '/':
                readWord(false);
                return Token.NAME;
            default:
                at--;
                if (c >= '0' && c <= '9') {
                    while (at < map.length && (map[at] >= '0' && map[at] <= '9' || map[at] == '.')) {
                        at++;
                    }
                    return Token.OTHER;
                }
                word = readWord(true);
                return Token.WORD;
        }
    }

    private Token hexOrDictionary(int depth) {
        int c = read();
        if (c == '<') {
            while (next(depth + 1) == Token.NAME) {
                next(depth + 1);
            }
            return Token.OTHER;
        }
        code = 0;
        boolean half = false;
        for (; c != -1 && c != '>'; c = read()) {
            int digit = Character.digit(c, 16);
            if (digit >= 0) {
                code = code << 4 | digit;
                half = !half;
            }
        }
        if (half) {
            code <<= 4;
        }
        return Token.HEX;
    }

    private void skipPast(char one, char other) {
        int c = read();
        while (c != -1 && c != one && c != other) {
            c = read();
        }
    }

    /** Up to a space or bracket, and for a command, a digit. Always takes at least one byte of a command. */
    private String readWord(boolean command) {
        int start = at;
        if (command) {
            at++;
        }
        while (at < map.length && " \t\r\n\0\f()<>[]{}/%".indexOf(map[at] & 0xFF) < 0
                && !(command && map[at] >= '0' && map[at] <= '9')) {
            at++;
        }
        return new String(map, start, at - start, java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
