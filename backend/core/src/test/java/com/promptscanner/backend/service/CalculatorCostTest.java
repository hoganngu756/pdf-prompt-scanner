package com.promptscanner.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class CalculatorCostTest {

    @Test
    void countsEachInstructionOnce() {
        assertEquals(5, CalculatorCost.of("{ dup 0.5 mul exch pop }", 1).orElseThrow());
    }

    @Test
    void countsBothSidesOfACondition() {
        // dup 0.5 gt, the choice, and one instruction on each side
        assertEquals(6, CalculatorCost.of("{ dup 0.5 gt { pop } { neg } ifelse }", 1).orElseThrow());
    }

    @Test
    void acceptsWhatDesignProgramsWrite() {
        assertTrue(CalculatorCost.of("""
                {% a spot colour in CMYK
                dup 0 mul exch dup 0.2 mul exch dup 0.85 mul exch 0.1 mul
                4 copy pop pop pop pop 4 1 roll 4 -1 roll
                3 index 0 lt { 4 1 roll } if }
                """, 1).isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Run by PDFBox although no if asks for it, twice over at each level
            "{ {{ 1 pop } dup } dup }",
            "{ { 1 } }",
            // The stack doubles with each
            "{ dup 2 copy 4 copy 8 copy 16 copy 32 copy 64 copy 128 copy 256 copy }",
            // How many is worked out as it runs
            "{ 2 3 mul copy }",
            "{ 99999999999 copy }",
            // Cut short, or more than one program
            "{ 1 add",
            "{ 1 add } { 2 add }",
            "1 add",
            ""})
    void givesNoFigureWhenThereIsNoTelling(String program) {
        assertTrue(CalculatorCost.of(program, 1).isEmpty());
    }

    @Test
    void doesNotOverflowOnDeepNesting() {
        assertTrue(CalculatorCost.of("{".repeat(200_000), 1).isEmpty());
    }
}
