package io.testforge.api.fuzz;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Masks request header and cookie values in a Schemathesis NDJSON report.
 *
 * <p>{@code --output-sanitize true} covers the console, JUnit and the recorded exchange, but
 * Schemathesis 4.24.3 still writes the generated case with its real {@code Authorization} value.
 * The report is an artifact CI uploads, so every value goes: a team's own header names are not
 * known here.
 */
final class NdjsonRedactor {

    static final String MASK = "[Filtered]";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private NdjsonRedactor() {
    }

    static void redact(Path report) {
        Path target = report.resolveSibling(report.getFileName() + ".tmp");
        try {
            try (BufferedReader lines = Files.newBufferedReader(report);
                    BufferedWriter out = Files.newBufferedWriter(target)) {
                String line;
                while ((line = lines.readLine()) != null) {
                    out.write(line.isBlank() ? line : redactLine(line));
                    out.write('\n');
                }
            }
            Files.move(target, report, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // A report that may hold a credential is not kept.
            deleteQuietly(target);
            deleteQuietly(report);
            throw new ApiFuzzException("Could not mask header values in " + report + ", the report was removed", e);
        }
    }

    private static String redactLine(String line) {
        try {
            JsonNode event = MAPPER.readTree(line);
            JsonNode recorder = event.path("ScenarioFinished").path("recorder");
            for (JsonNode recorded : recorder.path("cases")) {
                mask(recorded.path("value").path("headers"));
                mask(recorded.path("value").path("cookies"));
            }
            for (JsonNode exchange : recorder.path("interactions")) {
                mask(exchange.path("request").path("headers"));
            }
            return MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            // The last line of a killed run. Not JSON on purpose: the parser must still report it.
            return "(unreadable line removed)";
        }
    }

    private static void mask(JsonNode values) {
        if (values instanceof ObjectNode object) {
            object.fieldNames().forEachRemaining(name -> object.put(name, MASK));
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // the caller already reports the first failure
        }
    }
}
