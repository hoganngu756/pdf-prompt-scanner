package com.promptscanner.backend.service;

import java.util.ArrayList;
import java.util.List;

/** Text recovered from outside the page content, with where each entry came from. */
final class RecoveredText {

    private final StringBuilder text = new StringBuilder();
    private final List<TextSection> sections = new ArrayList<>();

    void add(String location, String entry) {
        text.append(entry);
        sections.add(new TextSection(location, entry));
    }

    List<TextSection> sections() {
        return sections;
    }

    @Override
    public String toString() {
        return text.toString();
    }
}
