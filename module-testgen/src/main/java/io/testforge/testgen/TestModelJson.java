package io.testforge.testgen;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code test-model.json} in and out. A model of another format version is
 * refused rather than read halfway.
 */
public final class TestModelJson {

    /** The schema every written model validates against, on the classpath. */
    public static final String SCHEMA_RESOURCE = "io/testforge/testgen/test-model.schema.json";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private TestModelJson() {
    }

    public static String write(TestModel model) {
        try {
            return MAPPER.writeValueAsString(model) + "\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A test model could not be written as JSON", e);
        }
    }

    public static void write(TestModel model, Path file) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, write(model), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + file, e);
        }
    }

    public static JsonNode tree(TestModel model) {
        return MAPPER.valueToTree(model);
    }

    public static TestModel read(String json) {
        try {
            return read(MAPPER.readTree(json));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not a test model: " + e.getOriginalMessage(), e);
        }
    }

    public static TestModel read(JsonNode tree) {
        int version = tree.path("formatVersion").asInt(-1);
        if (version != TestModel.FORMAT_VERSION) {
            throw new IllegalArgumentException("Test model format version " + version + " is not "
                    + TestModel.FORMAT_VERSION + ", the one this TestForge reads");
        }
        try {
            return MAPPER.treeToValue(tree, TestModel.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not a test model: " + e.getOriginalMessage(), e);
        }
    }

    public static TestModel read(Path file) {
        try {
            return read(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + file, e);
        }
    }
}
