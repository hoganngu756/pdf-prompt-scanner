package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.common.function.type4.Parser;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Works out how many steps a PDF calculator function can take, without running it.
 *
 * The language has no loops, but PDFBox runs more than the language allows: a
 * procedure left on the stack is run too, and can be copied there first, which
 * doubles the work each time. So the cost is only known for a program written
 * as the standard says, with every procedure given straight to an {@code if} or
 * {@code ifelse}; each instruction then runs at most once.
 *
 * What one costs depends on how full the stack is, so that is followed too.
 */
final class CalculatorCost {

    /** Values on the stack. The standard promises programs only 100. */
    private static final int MAX_STACK = 200;

    /** Procedures within procedures. */
    private static final int MAX_NESTING = 32;

    private static final Set<String> TAKE_TWO_GIVE_ONE = Set.of("add", "atan", "div", "exp", "idiv", "mod", "mul",
            "sub", "and", "bitshift", "eq", "ge", "gt", "le", "lt", "ne", "or", "xor");

    /** Not a program the standard allows, or one that needs too much. */
    private static final class Unbounded extends RuntimeException {
        Unbounded() {
            super("no sure limit on this function's work", null, false, false);
        }
    }

    private final List<String> tokens;
    private int next;
    private long steps;

    private CalculatorCost(List<String> tokens) {
        this.tokens = tokens;
    }

    /** The most steps it can take, or empty if there is no telling. */
    static OptionalLong of(String program, int inputs) {
        List<String> tokens = new ArrayList<>();
        // PDFBox's own, so the program is split up just as it will be when it runs
        Parser.parse(program, new Parser.AbstractSyntaxHandler() {
            @Override
            public void token(CharSequence text) {
                tokens.add(text.toString());
            }
        });
        CalculatorCost cost = new CalculatorCost(tokens);
        try {
            cost.expect("{");
            cost.procedure(inputs, 0);
            return cost.next == tokens.size() ? OptionalLong.of(cost.steps) : OptionalLong.empty();
        } catch (Unbounded e) {
            return OptionalLong.empty();
        }
    }

    private String take() {
        if (next >= tokens.size()) {
            throw new Unbounded();
        }
        return tokens.get(next++);
    }

    private void expect(String token) {
        if (!take().equals(token)) {
            throw new Unbounded();
        }
    }

    /**
     * Follows a procedure to its closing brace.
     *
     * @param stack the most values there can be on the stack when it starts
     * @return the most there can be when it ends
     */
    private int procedure(int stack, int nesting) {
        if (nesting > MAX_NESTING) {
            throw new Unbounded();
        }
        String previous = "";
        while (true) {
            String token = take();
            if (token.equals("}")) {
                return stack;
            }
            steps++;
            if (token.equals("{")) {
                stack = condition(stack, nesting);
            } else {
                stack = after(token, previous, stack);
            }
            if (stack > MAX_STACK) {
                throw new Unbounded();
            }
            previous = token;
        }
    }

    /** A procedure and the if, or another and the ifelse, that it is for. */
    private int condition(int stack, int nesting) {
        int before = Math.max(0, stack - 1);
        int after = Math.max(before, procedure(before, nesting + 1));
        String token = take();
        if (token.equals("{")) {
            after = Math.max(after, procedure(before, nesting + 1));
            expect("ifelse");
        } else if (!token.equals("if")) {
            throw new Unbounded();
        }
        return after;
    }

    private int after(String token, String previous, int stack) {
        if (TAKE_TWO_GIVE_ONE.contains(token)) {
            return Math.max(1, stack - 1);
        }
        return switch (token) {
            case "abs", "ceiling", "cos", "cvi", "cvr", "floor", "ln", "log", "neg", "round", "sin", "sqrt",
                 "truncate", "not", "exch", "index" -> stack;
            case "pop" -> Math.max(0, stack - 1);
            case "roll" -> {
                steps += stack;
                yield Math.max(0, stack - 2);
            }
            case "copy" -> {
                // How many is only known when the number is written there
                int copies = wholeNumber(previous);
                steps += copies;
                yield stack - 1 + copies;
            }
            // Numbers, true, false and dup. An unknown word ends the program
            default -> stack + 1;
        };
    }

    private static int wholeNumber(String token) {
        if (!token.matches("\\d{1,4}")) {
            throw new Unbounded();
        }
        return Integer.parseInt(token);
    }
}
