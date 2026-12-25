package com.promptscanner.backend.service;

import com.promptscanner.backend.util.TextNormalizer;

import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.TextPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Marks the words on the page that a wording rule matched. */
final class RuleHighlighter {

    private static final Logger log = LoggerFactory.getLogger(RuleHighlighter.class);

    private final PageMarks marks;

    private final List<Pattern> highlightPatterns;
    private final StringBuilder pageText = new StringBuilder();
    private final List<TextPosition> pageGlyphs = new ArrayList<>();

    private final OperatorBudget budget;

    RuleHighlighter(List<Pattern> highlightPatterns, PageMarks marks, OperatorBudget budget) {
        this.highlightPatterns = highlightPatterns;
        this.marks = marks;
        this.budget = budget;
    }

    void startPage() {
        pageText.setLength(0);
        pageGlyphs.clear();
    }

    /** Adds a space or line break that no glyph on the page stands for. */
    void separate(String separator) {
        append(separator, null);
    }

    /** Adds the glyphs to the page text the rules are matched against, remembering where each came from. */
    void collect(List<TextPosition> textPositions) {
        TextPosition previous = null;
        for (TextPosition tp : textPositions) {
            if (previous != null && SlantedText.gapBetween(previous, tp)
                    > previous.getWidthOfSpace() * 0.5f) {
                append(" ", null);
            }
            // Folded one glyph at a time, so a disguised spelling still matches
            // while every character keeps its position.
            append(TextNormalizer.normalize(tp.getUnicode()), tp);
            previous = tp;
        }
    }

    private void append(String value, TextPosition source) {
        if (highlightPatterns.isEmpty()) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            pageText.append(value.charAt(i));
            pageGlyphs.add(source);
        }
    }

    /**
     * Highlights the glyphs of every whole rule match on the page. Matching single
     * words from the rules instead lit up ordinary prose: "with", "developer", and
     * "modernized" for the "mode" in "developer mode".
     *
     * Out of time, the matches found so far are marked. The marks only help a
     * reader find the words: the rules are checked on the whole text separately.
     */
    void highlightMatches(PDPage page, int pageIndex) {
        String lines = pageText.toString();
        // A rule may span a wrapped line, but not two sentences.
        char[] joined = lines.toCharArray();
        char lastVisible = 0;
        for (int i = 0; i < joined.length; i++) {
            if (joined[i] == '\n' && ".!?\n".indexOf(lastVisible) < 0) {
                joined[i] = ' ';
            }
            if (lines.charAt(i) != ' ') {
                lastVisible = lines.charAt(i);
            }
        }

        BitSet matched = new BitSet(lines.length());
        try {
            for (String candidate : List.of(lines, new String(joined))) {
                TimedText timed = new TimedText(candidate, budget::isOutOfTime);
                for (Pattern pattern : highlightPatterns) {
                    Matcher matcher = pattern.matcher(timed);
                    for (int found = 0; found < PageMarks.MAX_HIGHLIGHTS_PER_PAGE && matcher.find(); found++) {
                        matched.set(matcher.start(), matcher.end());
                    }
                }
            }
        } catch (TimedText.OutOfTime e) {
            log.warn("Page {}: time ran out before every rule match was marked.", pageIndex + 1);
        }

        // One rectangle per matched stretch of a line.
        List<TextPosition> stretch = new ArrayList<>();
        for (int i = 0; i <= lines.length(); i++) {
            boolean inStretch = i < lines.length() && matched.get(i) && lines.charAt(i) != '\n';
            if (inStretch) {
                if (pageGlyphs.get(i) != null) {
                    stretch.add(pageGlyphs.get(i));
                }
            } else if (!stretch.isEmpty()) {
                marks.addHighlight(pageIndex, PageMarks.highlightOf(stretch, page));
                stretch.clear();
            }
        }
    }
}
