package com.promptscanner.backend.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One script of a fillable form, split into tokens, and the test of whether it is
 * the ordinary kind: one that only formats, checks, totals or clears fields and
 * tells the user when an entry is wrong.
 *
 * The code is never run. It is ordinary only if every function it calls and every
 * property it sets is on the lists below, and it uses no construct that could
 * reach a function some other way. What isn't understood isn't ordinary, so a
 * mistake here leaves a form Inconclusive rather than clearing it.
 */
final class FormScript {

    /** Where a script comes from, which decides what it may do and what names mean. */
    enum Kind {
        /** Run when the document opens, before anything else. */
        OPENING,
        /** Run when a page opens, or something is closed, saved or printed. */
        AUTOMATIC,
        /** Run when the reader uses a field, link or bookmark. */
        FIELD,
        /** Part of an XFA form, whose fields are variables. */
        XFA,
        /** Not JavaScript, so not understood. */
        OTHER_LANGUAGE
    }

    /** Functions Acrobat supplies for field formats and sums, and JavaScript's own conversions. */
    private static final Set<String> FUNCTIONS = Set.of(
            "AFNumber_Format", "AFNumber_Keystroke", "AFPercent_Format", "AFPercent_Keystroke",
            "AFDate_Format", "AFDate_Keystroke", "AFDate_FormatEx", "AFDate_KeystrokeEx",
            "AFTime_Format", "AFTime_Keystroke", "AFTime_FormatEx", "AFTime_KeystrokeEx",
            "AFSpecial_Format", "AFSpecial_Keystroke", "AFSpecial_KeystrokeEx",
            "AFSimple", "AFSimple_Calculate", "AFRange_Validate", "AFMakeNumber", "AFMergeChange",
            "AFExtractNums", "AFParseDateEx",
            "Number", "String", "Boolean", "parseInt", "parseFloat", "isNaN", "isFinite", "getField");

    /**
     * Left behind by the tool the IRS makes its forms with: its scripts call these
     * and nothing defines them, so they stop there. A script that does define one
     * is not taken as ordinary.
     */
    private static final Set<String> IRS_PLACEHOLDERS = Set.of("comment", "MainCalculation");

    /** None of these reaches outside the form, or runs a string or a function it is given. */
    private static final Set<String> METHODS = Set.of(
            "getField", "alert", "beep", "scand", "printd", "printf", "printx", "setFocus", "resetForm",
            "calculateNow", "getArray", "isBoxChecked", "checkThisBox",
            "messageBox", "resetData", "resolveNode", "resolveNodes", "item", "isPropertySpecified", "page", "pageCount",
            "test", "exec", "match", "search", "replace", "split", "join", "indexOf", "lastIndexOf", "substring",
            "substr", "slice", "charAt", "charCodeAt", "toUpperCase", "toLowerCase", "toString", "valueOf", "toFixed",
            "trim", "concat", "push", "pop", "shift", "reverse",
            "round", "floor", "ceil", "abs", "min", "max", "pow", "sqrt",
            "getDate", "getDay", "getMonth", "getFullYear", "getYear", "getTime", "getHours", "getMinutes",
            "getSeconds", "setDate", "setMonth", "setFullYear", "setHours", "setMinutes", "setSeconds");

    /**
     * Acrobat's own functions that can be called by name alone and reach outside
     * the form. A script that defines one of the same name could fail to load,
     * and a call meant for it would reach Acrobat's.
     */
    private static final Set<String> RESERVED = Set.of(
            "submitForm", "mailDoc", "mailForm", "getURL", "gotoNamedDest", "print", "saveAs", "closeDoc",
            "exportDataObject", "importDataObject", "createDataObject", "openDataObject", "removeDataObject",
            "setDataObjectContents", "exportAsFDF", "exportAsFDFStr", "exportAsText", "exportAsXFDF",
            "exportAsXFDFStr", "exportXFAData", "importAnFDF", "importAnXFDF", "importTextData", "importXFAData",
            "importIcon", "addScript", "setAction", "setPageAction", "setPageOpen", "addField", "removeField",
            "addAnnot", "addLink", "addWatermarkFromText", "addWatermarkFromFile", "insertPages", "extractPages",
            "replacePages", "deletePages", "newPage", "createTemplate", "spawnPageFromTemplate", "embedDocAsDataObject",
            "embedSoundAsDataObject", "encryptForRecipients", "encryptUsingPolicy", "getAnnots", "syncAnnotScan");

    private static final Set<String> CONSTRUCTORS = Set.of("Object", "Array", "Date", "RegExp", "String", "Number");

    /**
     * Properties a script may set. Those that hide or recolour a field are left
     * out: they could show the reader something other than what the file says.
     */
    private static final Set<String> WRITABLE = Set.of(
            "value", "change", "rc", "readonly", "required", "selStart", "selEnd",
            "rawValue", "formattedValue", "access", "mandatory", "newText", "dataLength", "length", "lastIndex");

    /** Followed by a bracket, these don't call anything. */
    private static final Set<String> KEYWORDS_BEFORE_BRACKET = Set.of(
            "if", "while", "for", "switch", "catch", "return", "typeof", "in", "case", "else", "do", "instanceof", "throw");
    private static final Set<String> OTHER_KEYWORDS = Set.of(
            "var", "let", "const", "function", "new", "this", "null", "true", "false", "break", "continue", "default",
            "try", "finally");
    private static final Set<String> FORBIDDEN_WORDS = Set.of(
            "eval", "Function", "with", "delete", "void", "class", "import", "export", "yield", "async", "await", "super",
            "debugger", "constructor", "prototype", "__proto__", "arguments", "callee", "caller");

    private static final Set<String> ASSIGNMENTS = Set.of(
            "=", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=", ">>>=", "++", "--");

    /** The text of Adobe's own update check may differ by language; what it goes on to do may not. */
    private static final Pattern ADOBE_MESSAGE = Pattern.compile("LANGUAGE|(?:Reader|Viewer)_string_\\w+");

    /** Markup, which older viewers accept inside JavaScript, and other ways of writing comments and strings. */
    private static final Pattern READ_DIFFERENTLY = Pattern.compile("<!--|-->|</|/>|`");
    private static final Pattern WORD = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Pattern NUMBER = Pattern.compile("0[xX][0-9a-fA-F]+|(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final Pattern OPERATOR = Pattern.compile(
            ">>>=|===|!==|>>>|<<=|>>=|=>|==|!=|<=|>=|&&|\\|\\||\\+\\+|--|[-+*/%&|^]=|<<|>>|[-{}()\\[\\];,<>+*/%&|^!~?:=.]");
    private static final String LINE_ENDS = "\n\r\u2028\u2029";

    private enum Type { WORD, NUMBER, STRING, REGEX, OPERATOR, END }

    private record Token(Type type, String text) {
        boolean is(String operator) {
            return type == Type.OPERATOR && text.equals(operator);
        }

        boolean isWord(String word) {
            return type == Type.WORD && text.equals(word);
        }
    }

    private static final Token END = new Token(Type.END, "");

    private static final class NotUnderstood extends RuntimeException {
        NotUnderstood() {
            super("script not understood", null, false, false);
        }
    }

    private final Kind kind;
    private final String code;
    /** Null when the code could not be split up reliably. */
    private final List<Token> tokens;
    private final List<String> comments = new ArrayList<>();
    private final Set<String> functions = new HashSet<>();

    /** @param code null when it could not be read in full */
    FormScript(String code, Kind kind) {
        this.kind = kind;
        this.code = code;
        List<Token> split = null;
        try {
            if (code != null && kind != Kind.OTHER_LANGUAGE) {
                split = tokenize(code);
                collectFunctions(split);
            }
        } catch (NotUnderstood e) {
            split = null;
        }
        this.tokens = split;
    }

    /** Functions the script defines whenever it runs, by name. */
    Set<String> functions() {
        return functions;
    }

    Kind kind() {
        return kind;
    }

    /** Null when it could not be read in full. */
    String code() {
        return code;
    }

    /**
     * The text in the script that isn't code: messages, values and comments. All
     * of it when the script couldn't be split up. Strings added together are
     * joined, so a sentence cut into pieces is still read as one.
     */
    List<String> texts() {
        if (tokens == null) {
            return code == null ? List.of() : List.of(code);
        }
        List<String> texts = new ArrayList<>(comments);
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).type() != Type.STRING) {
                continue;
            }
            joined.append(tokens.get(i).text());
            if (!(at(i + 1).is("+") && at(i + 2).type() == Type.STRING)) {
                texts.add(joined.toString());
                joined.setLength(0);
            }
        }
        return texts;
    }

    /** The code with its layout, comments and version numbers taken out. Null if not understood. */
    String shape() {
        if (tokens == null) {
            return null;
        }
        StringBuilder shape = new StringBuilder();
        for (Token token : tokens) {
            boolean number = NUMBER.matcher(token.text()).matches();
            shape.append(number ? "#" : token.type() == Type.STRING ? '"' + token.text() + '"' : token.text()).append(' ');
        }
        return shape.toString();
    }

    // ----- splitting into tokens -----

    private List<Token> tokenize(String code) {
        if (READ_DIFFERENTLY.matcher(code).find()) {
            throw new NotUnderstood();
        }
        List<Token> found = new ArrayList<>();
        Matcher word = WORD.matcher(code);
        Matcher number = NUMBER.matcher(code);
        Matcher operator = OPERATOR.matcher(code);
        int i = 0;
        while (i < code.length()) {
            char c = code.charAt(i);
            if (c == ' ' || c == '\t' || c == '\f' || c == '\u000B' || LINE_ENDS.indexOf(c) >= 0) {
                i++;
            } else if (code.startsWith("//", i)) {
                int end = lineEnd(code, i);
                comments.add(code.substring(i + 2, end).trim());
                i = end;
            } else if (code.startsWith("/*", i)) {
                int end = code.indexOf("*/", i + 2);
                if (end < 0) {
                    throw new NotUnderstood();
                }
                comments.add(code.substring(i + 2, end).trim());
                i = end + 2;
            } else if (c == '"' || c == '\'') {
                StringBuilder value = new StringBuilder();
                i = readString(code, i, value);
                found.add(new Token(Type.STRING, value.toString()));
            } else if (c == '/' && startsRegex(found, code, i)) {
                int end = regexEnd(code, i);
                found.add(new Token(Type.REGEX, code.substring(i, end)));
                i = end;
            } else {
                Type type = word.region(i, code.length()).lookingAt() ? Type.WORD
                        : number.region(i, code.length()).lookingAt() ? Type.NUMBER : Type.OPERATOR;
                Matcher match = type == Type.WORD ? word : type == Type.NUMBER ? number : operator;
                if (type == Type.OPERATOR && !operator.region(i, code.length()).lookingAt()) {
                    throw new NotUnderstood();
                }
                // Operators are few and frequent, so all of a kind share one string
                found.add(new Token(type, type == Type.OPERATOR ? match.group().intern() : match.group()));
                i = match.end();
            }
        }
        return found;
    }

    private static int lineEnd(String code, int from) {
        int i = from;
        while (i < code.length() && LINE_ENDS.indexOf(code.charAt(i)) < 0) {
            i++;
        }
        return i;
    }

    /** Reads the string that starts at {@code from}, and returns where it ends. */
    private static int readString(String code, int from, StringBuilder value) {
        char quote = code.charAt(from);
        for (int i = from + 1; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == quote) {
                return i + 1;
            }
            if (LINE_ENDS.indexOf(c) >= 0) {
                break;
            }
            if (c != '\\') {
                value.append(c);
                continue;
            }
            if (++i >= code.length() || LINE_ENDS.indexOf(code.charAt(i)) >= 0) {
                break;
            }
            char escaped = code.charAt(i);
            int digits = escaped == 'x' ? 2 : escaped == 'u' ? 4 : 0;
            if (digits > 0) {
                try {
                    value.append((char) Integer.parseInt(code.substring(i + 1, i + 1 + digits), 16));
                } catch (RuntimeException e) {
                    throw new NotUnderstood();
                }
                i += digits;
            } else {
                value.append(switch (escaped) {
                    case 'n', 'r', 't', 'f', 'v', 'b' -> ' ';
                    default -> escaped;
                });
            }
        }
        throw new NotUnderstood();
    }

    /**
     * Whether a slash starts a pattern or divides. After a closing bracket or ++
     * it can be either, and taking one for the other would misread everything up
     * to the next slash, so it is given up on unless it can only divide.
     */
    private static boolean startsRegex(List<Token> before, String code, int at) {
        if (before.isEmpty()) {
            return true;
        }
        Token last = before.get(before.size() - 1);
        if (last.is(")") || last.is("}") || last.is("++") || last.is("--")) {
            if (code.substring(at + 1, lineEnd(code, at)).indexOf('/') >= 0) {
                throw new NotUnderstood();
            }
            return false;
        }
        if (last.type() == Type.WORD) {
            boolean property = before.size() > 1 && before.get(before.size() - 2).is(".");
            return !property && KEYWORDS_BEFORE_BRACKET.contains(last.text());
        }
        return last.type() == Type.OPERATOR && !last.is("]");
    }

    private static int regexEnd(String code, int from) {
        boolean inClass = false;
        for (int i = from + 1; i < code.length() && LINE_ENDS.indexOf(code.charAt(i)) < 0; i++) {
            char c = code.charAt(i);
            if (c == '\\') {
                i++;
                if (i < code.length() && LINE_ENDS.indexOf(code.charAt(i)) >= 0) {
                    break;
                }
            } else if (c == '[') {
                inClass = true;
            } else if (c == ']') {
                inClass = false;
            } else if (c == '/' && !inClass) {
                int end = i + 1;
                while (end < code.length() && Character.isLetter(code.charAt(end))) {
                    end++;
                }
                return end;
            }
        }
        throw new NotUnderstood();
    }

    private void collectFunctions(List<Token> all) {
        int depth = 0;
        for (int i = 0; i < all.size(); i++) {
            Token token = all.get(i);
            if (token.is("{")) {
                depth++;
            } else if (token.is("}")) {
                depth--;
            } else if (depth == 0 && token.isWord("function") && i + 1 < all.size()
                    && all.get(i + 1).type() == Type.WORD) {
                functions.add(all.get(i + 1).text());
            }
        }
    }

    // ----- judging -----

    private Token at(int i) {
        return i >= 0 && i < tokens.size() ? tokens.get(i) : END;
    }

    /**
     * Names only ever given whole numbers, among all the scripts: they share their
     * variables, so one could change another's.
     */
    static Set<String> counters(Collection<FormScript> scripts) {
        Set<String> numbers = new HashSet<>();
        Set<String> others = new HashSet<>();
        for (FormScript script : scripts) {
            if (script.tokens != null) {
                script.collectCounters(numbers, others);
            }
        }
        numbers.removeAll(others);
        return numbers;
    }

    private void collectCounters(Set<String> numbers, Set<String> others) {
        boolean parameters = false;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.isWord("function") || token.isWord("catch")) {
                parameters = true;
            } else if (token.is(")") || token.is("{")) {
                parameters = false;
            }
            if (token.type() != Type.WORD || at(i - 1).is(".")) {
                continue;
            }
            Token next = at(i + 1);
            boolean assigned = next.type() == Type.OPERATOR && ASSIGNMENTS.contains(next.text())
                    && !next.is("++") && !next.is("--");
            boolean toNumber = (next.is("=") || next.is("+=") || next.is("-=")) && at(i + 2).type() == Type.NUMBER
                    && (at(i + 3).is(";") || at(i + 3).is(",") || at(i + 3).is(")"));
            if (toNumber) {
                numbers.add(token.text());
            } else if (assigned || parameters || next.isWord("in") || next.isWord("of")) {
                others.add(token.text());
            }
        }
    }

    /**
     * @param shared      functions the form's other scripts can count on being there
     * @param objects     names of XFA script objects, whose functions are called as {@code object.function()}
     * @param objectFunctions the functions of those objects
     * @param counters    see {@link #counters}
     */
    boolean isOrdinary(Set<String> shared, Set<String> objects, Set<String> objectFunctions, Set<String> counters) {
        if (tokens == null) {
            return false;
        }
        try {
            check(shared, objects, objectFunctions, counters);
            return true;
        } catch (NotUnderstood e) {
            return false;
        }
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new NotUnderstood();
        }
    }

    private void check(Set<String> shared, Set<String> objects, Set<String> objectFunctions, Set<String> counters) {
        // What each open bracket is: itself, or "i" for an index, "f" for a function's
        // body, "r" for the first argument of replace and "R" for its second
        Deque<String> open = new ArrayDeque<>();
        int functionDepth = 0;
        boolean functionOpening = false;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            Token before = at(i - 1);
            Token next = at(i + 1);
            if ("i".equals(open.peek()) && !token.is("]")) {
                // Only counted places in a list: a name in the index could pick any function
                require(token.type() == Type.NUMBER || token.is("+") || token.is("-")
                        || (token.type() == Type.WORD && counters.contains(token.text())));
            }
            switch (token.type()) {
                case WORD -> {
                    boolean topLevelAutomatic = (kind == Kind.AUTOMATIC || kind == Kind.OPENING) && functionDepth == 0;
                    checkWord(i, shared, objects, objectFunctions, topLevelAutomatic);
                    functionOpening |= token.isWord("function");
                }
                case STRING -> require(!next.is("(") && !(next.is(":") && (before.is("{") || before.is(","))));
                case NUMBER, REGEX -> require(!next.is("("));
                case OPERATOR -> {
                    switch (token.text()) {
                        case "=>" -> require(false);
                        case "(" -> {
                            require(!before.is("."));
                            open.push(before.isWord("replace") ? "r" : "(");
                        }
                        case "," -> {
                            require(!"R".equals(open.peek()));
                            if ("r".equals(open.peek())) {
                                open.pop();
                                open.push("R");
                            }
                        }
                        case "[" -> {
                            boolean index = before.is(")") || before.is("]") || before.is("}")
                                    || before.type() == Type.STRING || (before.type() == Type.WORD
                                    && !KEYWORDS_BEFORE_BRACKET.contains(before.text()));
                            require(!before.is("{") && !before.is("."));
                            open.push(index ? "i" : "[");
                        }
                        case "{" -> {
                            open.push(functionOpening ? "f" : "{");
                            functionDepth += functionOpening ? 1 : 0;
                            functionOpening = false;
                        }
                        case ")", "]", "}" -> {
                            require(!open.isEmpty());
                            String closed = open.pop();
                            String expected = switch (closed) {
                                case "(", "r", "R" -> ")";
                                case "[", "i" -> "]";
                                default -> "}";
                            };
                            require(token.text().equals(expected) && !next.is("("));
                            if (closed.equals("f")) {
                                functionDepth--;
                            }
                            // Given a function instead of a string, replace would call it
                            require(!closed.equals("R") || (before.type() == Type.STRING && at(i - 2).is(",")));
                            // Assigning to several places at once, or computing a key
                            require(!(closed.equals("[") && (next.is("=") || next.is(":")))
                                    && !(token.is("}") && next.is("=")));
                        }
                        default -> { }
                    }
                }
                default -> { }
            }
        }
        require(open.isEmpty());
    }

    private void checkWord(int i, Set<String> shared, Set<String> objects, Set<String> objectFunctions,
                           boolean topLevelAutomatic) {
        String name = tokens.get(i).text();
        Token before = at(i - 1);
        Token next = at(i + 1);
        boolean assigned = next.type() == Type.OPERATOR && ASSIGNMENTS.contains(next.text());
        require(!FORBIDDEN_WORDS.contains(name));

        if (before.is(".")) {
            if (next.is("(")) {
                boolean ofObject = at(i - 2).type() == Type.WORD && !at(i - 3).is(".") && objects.contains(at(i - 2).text());
                require(METHODS.contains(name) || (ofObject && objectFunctions.contains(name)));
                require(!topLevelAutomatic || !name.equals("resetForm"));
                return;
            }
            // A function on the lists is only ever called, so none can be swapped for another
            require(!METHODS.contains(name) || kind == Kind.XFA && !assigned && (name.equals("page") || name.equals("item")));
            if (assigned && !isAdobesObject(i)) {
                require(WRITABLE.contains(name) && !topLevelAutomatic);
            }
            return;
        }
        if (KEYWORDS_BEFORE_BRACKET.contains(name)) {
            return;
        }
        if (name.equals("function")) {
            require(functions.contains(next.text()) && !RESERVED.contains(next.text()));
            return;
        }
        if (OTHER_KEYWORDS.contains(name)) {
            require(!next.is("("));
            return;
        }
        boolean known = FUNCTIONS.contains(name) || functions.contains(name) || shared.contains(name);
        if (before.isWord("function")) {
            require(next.is("(") && !FUNCTIONS.contains(name) && !IRS_PLACEHOLDERS.contains(name));
            return;
        }
        if (before.isWord("new")) {
            require(CONSTRUCTORS.contains(name));
            return;
        }
        if (next.is("(")) {
            require((known && !(topLevelAutomatic && !FUNCTIONS.contains(name)))
                    || (kind == Kind.XFA && IRS_PLACEHOLDERS.contains(name)));
            return;
        }
        // Named without being called: as a value, a parameter or a variable it could stand for another
        require(!known && (!objects.contains(name) || next.is(".")));
        // Nor may an object be given a function under the name of a listed one
        boolean key = (before.is("{") || before.is(",")) && (next.is(":") || next.is(",") || next.is("}"));
        require(!METHODS.contains(name) || !(assigned || key));
        require(!assigned || !name.equals("ADBE") || isNewObject(i + 2));
    }

    /** The object Adobe's own scripts keep their messages in. */
    private boolean isAdobesObject(int i) {
        if (!at(i + 1).is("=")) {
            return false;
        }
        String name = tokens.get(i).text();
        if (name.equals("ADBE")) {
            return isNewObject(i + 2);
        }
        return at(i - 2).isWord("ADBE") && ADOBE_MESSAGE.matcher(name).matches() && at(i + 2).type() == Type.STRING;
    }

    private boolean isNewObject(int i) {
        return at(i).isWord("new") && at(i + 1).isWord("Object") && at(i + 2).is("(") && at(i + 3).is(")");
    }
}
