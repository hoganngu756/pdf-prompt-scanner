package com.promptscanner.backend.cli;

/**
 * Makes text from a scanned document safe to print.
 *
 * Quotes, locations and file names come from the PDF or the user's file system,
 * so a crafted document could carry escape sequences that retitle or clear the
 * terminal, rewrite earlier lines, or bidi overrides that make a quote read
 * differently from what it holds. Such characters are shown as {@code \\uXXXX}
 * instead of being sent to the terminal.
 */
final class Terminal {

    private Terminal() {}

    /** The text with every control, format and separator character shown escaped. */
    static String safe(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(c -> {
            if (printable(c)) {
                out.appendCodePoint(c);
            } else if (c <= 0xFFFF) {
                out.append(String.format("\\u%04X", c));
            } else {
                // Braced, so a following digit is not read as part of the code
                out.append(String.format("\\u{%X}", c));
            }
        });
        return out.toString();
    }

    private static boolean printable(int c) {
        return switch (Character.getType(c)) {
            // C0 and C1 controls, including ESC, newline and tab
            case Character.CONTROL,
                 // Bidi overrides and isolates, zero-width characters, tag characters
                 Character.FORMAT,
                 Character.LINE_SEPARATOR,
                 Character.PARAGRAPH_SEPARATOR,
                 // A lone half of a surrogate pair
                 Character.SURROGATE,
                 Character.UNASSIGNED -> false;
            default -> true;
        };
    }

    /**
     * Runs of whitespace, newlines included, become one space, and the text is
     * cut to {@code max} characters with an ellipsis marking the cut.
     */
    static String shorten(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.strip().replaceAll("\\s+", " ");
        if (flat.codePointCount(0, flat.length()) <= max) {
            return flat;
        }
        // Counted in code points, so a surrogate pair is never split
        return flat.substring(0, flat.offsetByCodePoints(0, max)) + "…";
    }
}
