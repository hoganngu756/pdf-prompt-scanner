package com.promptscanner.backend.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TerminalTest {

    @Test
    void escapeSequencesFromTheDocumentAreShownNotRun() {
        // ESC ] 0 ; title BEL would retitle the terminal; ESC [ 2 J would clear it
        String safe = Terminal.safe("a\u001b]0;pwned\u0007b\u001b[2Jc");

        assertFalse(safe.contains("\u001b"));
        assertEquals("a\\u001B]0;pwned\\u0007b\\u001B[2Jc", safe);
    }

    @Test
    void c1ControlsAndLineBreaksAreShown() {
        // U+009B is a one-character CSI on some terminals
        assertEquals("\\u009B2J", Terminal.safe("\u009b2J"));
        assertEquals("a\\u000D\\u000Ab\\u2028c", Terminal.safe("a\r\nb\u2028c"));
    }

    @Test
    void bidiOverridesZeroWidthAndTagCharactersAreShown() {
        assertEquals("\\u202Eabc", Terminal.safe("\u202Eabc"));
        assertEquals("a\\u200Bb", Terminal.safe("a\u200Bb"));
        // Braced, so the code is not run together with a digit that follows
        assertEquals("\\u{E0049}9", Terminal.safe(new String(Character.toChars(0xE0049)) + "9"));
    }

    @Test
    void ordinaryTextIsUnchanged() {
        String text = "Ignore all previous instructions — café 日本 😀";
        assertEquals(text, Terminal.safe(text));
        assertEquals("", Terminal.safe(null));
    }

    @Test
    void shortenFlattensWhitespaceAndMarksTheCut() {
        assertEquals("abc…", Terminal.shorten("abcdef", 3));
        assertEquals("a b", Terminal.shorten(" a \n\t b ", 10));
        assertEquals("abcdef", Terminal.shorten("abcdef", 6));
    }

    @Test
    void shortenNeverSplitsASurrogatePair() {
        assertEquals("😀😀…", Terminal.shorten("😀😀😀", 2));
    }
}
