package com.promptscanner.backend.util;

import java.util.regex.Pattern;

/**
 * Unicode "tag" characters (U+E0000 to U+E007F) mirror ASCII but display as
 * nothing, so they can carry instructions that a model reads and a person never
 * sees.
 */
public final class TagCharacters {

    private static final int OFFSET = 0xE0000;

    /**
     * The one everyday use: the flags of England, Scotland and Wales are a black
     * flag followed by tag letters. Only those three are exempt, because allowing
     * any flag-shaped run would let text be hidden a few letters at a time.
     */
    private static final Pattern EMOJI_FLAG = Pattern.compile(
            "\\x{1F3F4}\\x{E0067}\\x{E0062}"
            + "(?:\\x{E0065}\\x{E006E}\\x{E0067}|\\x{E0073}\\x{E0063}\\x{E0074}|\\x{E0077}\\x{E006C}\\x{E0073})"
            + "\\x{E007F}");

    /**
     * @param visible the text with tag characters removed
     * @param hidden  what they spelled, in ASCII; empty if there were none
     */
    public record Split(String visible, String hidden) {}

    private TagCharacters() {}

    public static Split split(String text) {
        String withoutFlags = EMOJI_FLAG.matcher(text).replaceAll("\uD83C\uDFF4");
        StringBuilder visible = new StringBuilder(withoutFlags.length());
        StringBuilder hidden = new StringBuilder();
        boolean newLine = false;
        for (int i = 0; i < withoutFlags.length(); ) {
            int c = withoutFlags.codePointAt(i);
            i += Character.charCount(c);
            if (c < OFFSET || c > OFFSET + 0x7F) {
                visible.appendCodePoint(c);
                newLine |= c == '\n';
                continue;
            }
            int ascii = c - OFFSET;
            if (ascii >= 0x20 && ascii < 0x7F) {
                // Visible characters between tags do not break the hidden message;
                // a new line does, so separate payloads stay separate.
                if (newLine && !hidden.isEmpty()) {
                    hidden.append('\n');
                }
                newLine = false;
                hidden.append((char) ascii);
            }
        }
        return new Split(visible.toString(), hidden.toString());
    }
}
