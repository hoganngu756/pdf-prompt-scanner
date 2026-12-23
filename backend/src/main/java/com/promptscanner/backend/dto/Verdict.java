package com.promptscanner.backend.dto;

import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/** The one answer a scan comes to, worked out by {@code Verdicts}. */
public record Verdict(State state, String headline, String summary) {

    public enum State {
        /** At least one check flagged the document. */
        INJECTION,
        /** Every enabled check ran over the whole document and none flagged it. */
        CLEAN,
        /** Nothing was flagged, but part of the document or a check was not examined. */
        INCONCLUSIVE;

        @JsonValue
        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
