package com.promptscanner.backend.cli;

import com.promptscanner.backend.dto.ScanResponse;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.PrintStream;

/**
 * Prints every file's result as one JSON array, for scripts and CI.
 *
 * Each entry is the web API's scan response with the file name added, so code
 * written against one reads the other. A file that could not be scanned gets
 * {@code file} and {@code error} and no verdict, as the API does.
 *
 * The rendered page previews are left out: they are images for the web app's
 * report, and base64 text would bury the results.
 *
 * Everything outside ASCII is written as a {@code \\uXXXX} escape. A JSON parser
 * reads back the document's exact text, but a person viewing the raw output in
 * a terminal is never sent its C1 controls or bidi overrides, which ordinary
 * JSON escaping would pass through.
 */
final class JsonReport implements Report {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private final PrintStream out;
    private final ArrayNode results = MAPPER.createArrayNode();

    JsonReport(PrintStream out) {
        this.out = out;
    }

    @Override
    public void scanned(String fileName, ScanResponse response) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("file", fileName);
        ObjectNode body = MAPPER.valueToTree(response);
        body.remove("previewImagesBase64");
        body.remove("previewPageNumbers");
        body.remove("previewsSkipped");
        body.remove("previewsPastLimit");
        entry.setAll(body);
        results.add(entry);
    }

    @Override
    public void failed(String fileName, String reason) {
        results.add(MAPPER.createObjectNode().put("file", fileName).put("error", reason));
    }

    @Override
    public void finish() {
        out.println(MAPPER.writeValueAsString(results));
    }
}
