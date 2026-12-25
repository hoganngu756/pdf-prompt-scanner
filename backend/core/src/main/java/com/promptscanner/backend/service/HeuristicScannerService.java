package com.promptscanner.backend.service;

import com.promptscanner.backend.config.HeuristicRuleProperties;
import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.util.TextNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class HeuristicScannerService {

    private static final Logger log = LoggerFactory.getLogger(HeuristicScannerService.class);

    private final HeuristicRuleProperties ruleProperties;

    /**
     * Compiling every rule on every scan is pure repeated work. The rule set is
     * fixed at boot, so this cache is filled once and never invalidated.
     */
    private final Map<String, Pattern> patternCache = new ConcurrentHashMap<>();

    public HeuristicScannerService(HeuristicRuleProperties ruleProperties) {
        this.ruleProperties = ruleProperties;
    }

    private Pattern patternFor(HeuristicRuleProperties.Rule rule) {
        String key = (rule.isRegex() ? "re:" : "lit:") + rule.getPhrase();
        return patternCache.computeIfAbsent(key, k -> rule.isRegex()
                ? Pattern.compile(rule.getPhrase(), Pattern.CASE_INSENSITIVE)
                : buildObfuscationTolerantPattern(rule.getPhrase()));
    }

    /**
     * Builds a regex pattern that tolerates whitespace and punctuation injection between characters.
     * Example: "bypass" matches "b y p a s s", "b.y.p.a.s.s", "b_y_p_a_s_s"
     *
     * The pattern is anchored at the start of a word, so a phrase cannot match from
     * the middle of a longer word: "act as a" does not fire on "react as a whole".
     *
     * Deliberately not anchored at the end. Trailing inflections usually carry the same
     * intent ("system prompt" should still catch "system prompts"), and for a security
     * scanner a missed injection costs more than an extra flag to review.
     */
    private Pattern buildObfuscationTolerantPattern(String phrase) {
        StringBuilder regex = new StringBuilder();

        // \b is only meaningful next to a word character, so anchor conditionally.
        if (!phrase.isEmpty() && isWordChar(phrase.charAt(0))) {
            regex.append("\\b");
        }

        char[] chars = phrase.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char c = chars[i];
            if (Character.isWhitespace(c)) {
                regex.append("[\\W_]+"); // At least some non-word character for space
            } else {
                // Escape regex specials just in case
                regex.append(Pattern.quote(String.valueOf(c)));
                // Limit optional non-word characters between letters to avoid ReDoS
                if (i < chars.length - 1 && !Character.isWhitespace(chars[i + 1])) {
                    regex.append("[\\W_]{0,3}");
                }
            }
        }

        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE);
    }

    private boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    public ScanResponse.HeuristicResult scan(String text) {
        return scan(text, List.of());
    }

    /**
     * @param sections the same text split by where it came from, used only to
     *                 say where a rule matched. Detection runs on {@code text}.
     */
    public ScanResponse.HeuristicResult scan(String text, List<TextSection> sections) {
        return check(text, sections, Duration.ZERO).result();
    }

    /** @param rulesNotRun rules left, wholly or partly, unchecked when time ran out */
    public record Check(ScanResponse.HeuristicResult result, int rulesNotRun) {}

    /**
     * @param timeLimit for all the rules together, after which those left are not
     *                  checked; zero for no limit
     */
    public Check check(String text, List<TextSection> sections, Duration timeLimit) {
        Instant deadline = Instant.now().plus(ScanTime.orUnlimited(timeLimit));
        BooleanSupplier outOfTime = () -> !Instant.now().isBefore(deadline);
        List<Finding> flags = new ArrayList<>();
        List<HeuristicRuleProperties.Rule> rules = ruleProperties.getRules();

        if (rules.isEmpty()) {
            // No rules means the engine checked nothing. Reporting "safe" here would
            // render a green badge for a scanner that is effectively switched off.
            log.warn("Heuristic scan requested but no rules are configured; reporting as not safe.");
            flags.add(Finding.of("Heuristic engine has no rules configured — this document was not "
                    + "checked. Add rules to heuristic-rules.yml and restart."));
            return new Check(new ScanResponse.HeuristicResult(false, flags, 0), 0);
        }

        if (text == null || text.trim().isEmpty()) {
            return new Check(new ScanResponse.HeuristicResult(true, flags, rules.size()), 0);
        }

        // Fold homoglyphs, compatibility forms, accents and zero-width padding so a
        // rule written in plain ASCII still matches a disguised spelling.
        String normalizedText = TextNormalizer.normalize(text);
        String unwrappedRaw = unwrap(text);
        String unwrapped = unwrap(normalizedText);
        Locator locator = new Locator(sections, normalizedText, unwrapped, outOfTime);
        java.util.Set<String> reported = new java.util.HashSet<>();

        int rulesNotRun = 0;
        for (int i = 0; i < rules.size(); i++) {
            HeuristicRuleProperties.Rule rule = rules.get(i);
            boolean found = false;
            try {
                Pattern pattern = patternFor(rule);

                found = found(pattern, normalizedText, unwrapped, outOfTime);
                if (found) {
                    String matchType = rule.isRegex() ? "regex pattern" : "phrase";
                    // If the raw text didn't match, the phrase was actively disguised --
                    // worth saying so, since that is itself evidence of intent.
                    boolean neededUnmasking = !found(pattern, text, unwrappedRaw, outOfTime);
                    Match where = locator.locate(pattern);
                    // Overlapping rules ("ignore all previous instructions" and the
                    // general override pattern) find the same words; report them once.
                    if (where.matched() != null && !reported.add(where.location() + "\u0000" + where.matched())) {
                        continue;
                    }
                    flags.add(new Finding("Detected suspicious " + matchType
                            + (neededUnmasking ? ", disguised with lookalike or hidden characters" : ""),
                            where.location(), where.excerpt(), where.matched()));
                }
            } catch (PatternSyntaxException e) {
                // A bad regex is a config error caught at boot, but stay resilient
                log.warn("Skipped invalid regex rule '{}': {}", rule.getPhrase(), e.getMessage());
            } catch (TimedText.OutOfTime e) {
                // A match counts even when there was no time left to say where it is
                if (found) {
                    flags.add(Finding.of("Detected suspicious " + (rule.isRegex() ? "regex pattern" : "phrase")));
                }
                rulesNotRun = rules.size() - i - (found ? 1 : 0);
                log.warn("Time ran out with {} of {} rules not fully checked.", rulesNotRun, rules.size());
                break;
            }
        }

        boolean isSafe = flags.isEmpty();
        return new Check(new ScanResponse.HeuristicResult(isSafe, flags, rules.size()), rulesNotRun);
    }

    /** Where a rule matched: the place, the words around it, and the words themselves. */
    record Match(String location, String excerpt, String matched) {}

    /** Characters of context quoted either side of a match. */
    private static final int CONTEXT_CHARS = 80;
    private static final int MAX_MATCH_CHARS = 300;
    /** Further places counted for "and N more places"; past this the count stops. */
    private static final int MAX_PLACES_COUNTED = 100;

    /**
     * Finds the first section a rule matches in, normalising each section once
     * and only when a rule needs it. A match that only exists across two
     * sections (a phrase split by a page break) is quoted without a location.
     */
    private static final class Locator {
        private final List<TextSection> sections;
        private final String[] normalized;
        private final String[] unwrapped;
        private final String wholeText;
        private final String wholeUnwrapped;
        private final BooleanSupplier outOfTime;

        Locator(List<TextSection> sections, String wholeText, String wholeUnwrapped,
                BooleanSupplier outOfTime) {
            this.sections = sections;
            this.normalized = new String[sections.size()];
            this.unwrapped = new String[sections.size()];
            this.wholeText = wholeText;
            this.wholeUnwrapped = wholeUnwrapped;
            this.outOfTime = outOfTime;
        }

        Match locate(Pattern pattern) {
            Match first = null;
            int others = 0;
            for (int i = 0; i < sections.size() && others < MAX_PLACES_COUNTED; i++) {
                if (normalized[i] == null) {
                    normalized[i] = TextNormalizer.normalize(sections.get(i).text());
                    unwrapped[i] = unwrap(normalized[i]);
                }
                Match match = match(pattern, normalized[i], unwrapped[i], sections.get(i).location());
                if (match == null) {
                    continue;
                }
                if (first == null) {
                    first = match;
                } else {
                    others++;
                }
            }
            if (first == null) {
                Match whole = match(pattern, wholeText, wholeUnwrapped, null);
                return whole != null ? whole : new Match(null, null, null);
            }
            if (others == 0) {
                return first;
            }
            String more = others >= MAX_PLACES_COUNTED ? MAX_PLACES_COUNTED + "+" : String.valueOf(others);
            return new Match(first.location() + ", and " + more + " more " + (others == 1 ? "place" : "places"),
                    first.excerpt(), first.matched());
        }

        private Match match(Pattern pattern, String text, String unwrapped, String location) {
            for (String candidate : new String[] {text, unwrapped}) {
                Matcher m = pattern.matcher(new TimedText(candidate, outOfTime));
                if (m.find()) {
                    return new Match(location, excerpt(candidate, m.start(), m.end()),
                            shorten(collapse(candidate.substring(m.start(), m.end())), MAX_MATCH_CHARS));
                }
            }
            return null;
        }

        /** The match with some words either side, cut at word boundaries. */
        private static String excerpt(String text, int start, int end) {
            int from = Math.max(0, start - CONTEXT_CHARS);
            int to = Math.min(text.length(), end + CONTEXT_CHARS);
            if (from > 0) {
                int space = indexOfWhitespace(text, from, start);
                if (space >= 0) {
                    from = space + 1;
                }
            }
            if (to < text.length()) {
                for (int i = to; i > end; i--) {
                    if (Character.isWhitespace(text.charAt(i - 1))) {
                        to = i - 1;
                        break;
                    }
                }
            }
            // Built from the same shortened match the finding reports, so the
            // client can find it in the quote and mark it.
            String body = collapse(text.substring(from, start))
                    + shorten(collapse(text.substring(start, end)), MAX_MATCH_CHARS)
                    + collapse(text.substring(end, to));
            return (from > 0 ? "\u2026" : "") + body.strip() + (to < text.length() ? "\u2026" : "");
        }

        private static int indexOfWhitespace(String text, int from, int before) {
            for (int i = from; i < before; i++) {
                if (Character.isWhitespace(text.charAt(i))) {
                    return i;
                }
            }
            return -1;
        }

        private static String collapse(String text) {
            return text.replaceAll("\\s+", " ");
        }

        private static String shorten(String text, int max) {
            return text.length() <= max ? text : text.substring(0, max) + "\u2026";
        }
    }

    /**
     * Joins lines broken inside a sentence, as paragraph wrapping leaves them,
     * with a single space. Blank lines and breaks after a full stop are kept:
     * joining those would let a rule span two unrelated sentences.
     *
     * Written out rather than as a pattern, which retried from every space of a
     * long run and so took time quadratic in its length: hours, for a file of spaces.
     */
    static String unwrap(String text) {
        StringBuilder joined = new StringBuilder(text.length());
        int copied = 0;
        for (int lineEnd = text.indexOf('\n'); lineEnd >= 0; lineEnd = text.indexOf('\n', lineEnd + 1)) {
            int from = lineEnd;
            while (from > copied && isSpaceWithinLine(text.charAt(from - 1))) {
                from--;
            }
            int to = lineEnd + 1;
            while (to < text.length() && isSpaceWithinLine(text.charAt(to))) {
                to++;
            }
            boolean endsSentence = from > 0 && ".!?\n".indexOf(text.charAt(from - 1)) >= 0;
            boolean beforeBlankLine = to < text.length() && text.charAt(to) == '\n';
            if (!endsSentence && !beforeBlankLine) {
                joined.append(text, copied, from).append(' ');
                copied = to;
            }
        }
        return joined.append(text, copied, text.length()).toString();
    }

    private static boolean isSpaceWithinLine(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\f' || c == '\u000B';
    }

    /**
     * Regex rules may expect a plain space or stay within one line, so they are
     * also tried with wrapped lines joined. The text as extracted is still tried
     * first, for rules that depend on where a line starts.
     */
    private static boolean found(Pattern pattern, String text, String unwrapped, BooleanSupplier outOfTime) {
        return pattern.matcher(new TimedText(text, outOfTime)).find()
                || pattern.matcher(new TimedText(unwrapped, outOfTime)).find();
    }

    /** The rules as compiled, so previews highlight exactly what the scan matches. */
    public List<Pattern> patterns() {
        List<Pattern> patterns = new ArrayList<>();
        for (HeuristicRuleProperties.Rule rule : ruleProperties.getRules()) {
            try {
                patterns.add(patternFor(rule));
            } catch (PatternSyntaxException e) {
                // Already logged by scan(); an invalid rule highlights nothing.
            }
        }
        return patterns;
    }
}
