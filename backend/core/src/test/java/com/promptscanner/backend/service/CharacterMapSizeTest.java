package com.promptscanner.backend.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class CharacterMapSizeTest {

    private static boolean isTooLarge(String map) {
        return CharacterMapSize.isTooLarge(map.getBytes(StandardCharsets.ISO_8859_1));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1 beginbfrange <00000000> <00FFFFFF> <0041> endbfrange",
            "1 beginbfrange<00000000><00FFFFFF><0041>endbfrange",
            "1 beginbfrange <00 00 00 00> <00FF\nFFFF> <0041>",
            "1 beginbfrange <00000000> <00ffffff> [<41>]",
            // What a range stands for can be anything, and still takes its place
            "3 beginbfrange <01> <02> %comment\n<00000000> <00FFFFFF> <0041>",
            "3 beginbfrange <01> <02> (]) <00000000> <00FFFFFF> <0041>",
            "3 beginbfrange <01> <02> [(]) [1] /a] <00000000> <00FFFFFF> <0041>",
            "3 beginbfrange <01> <02> <</a <01>>> <00000000> <00FFFFFF> <0041>",
            // A list that ends early, and another after it
            "9 beginbfrange <05> <01> 1 beginbfrange <00000000> <00FFFFFF> <0041>",
            "9 beginbfrange <01> 1 beginbfrange <00000000> <00FFFFFF> <0041>",
            // An odd digit is the first half of a byte
            "1 beginbfrange <0> <1000000> <0041>"})
    void countsEveryWayOfWritingARange(String map) {
        assertTrue(isTooLarge(map));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "1 begincodespacerange <0000> <FFFF> endcodespacerange 1 beginbfrange <0000> <FFFF> <0000> endbfrange",
            "2 beginbfchar <00000001> <0041> <7FFFFFFF> <0042> endbfchar",
            "1 begincidrange <00000000> <7FFFFFFF> 0 endcidrange",
            "1 beginbfrange <7FFFFFFF> <00000000> <0041> endbfrange",
            "1 beginbfrange <00", "1 beginbfrange [", "1 beginbfrange <<", "(", "%", "/", "1", ")"})
    void acceptsOrdinaryAndDamagedMaps(String map) {
        assertFalse(isTooLarge(map));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[", "<</a"})
    void refusesListsNestedWithoutEnd(String open) {
        assertTrue(isTooLarge("1 beginbfrange <01> <02> " + open.repeat(100_000)));
    }
}
