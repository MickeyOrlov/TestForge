package io.testforge.testgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.testforge.testgen.TestModel.Schema;
import java.util.Map;

/**
 * Synthetic values shaped by a schema — never taken from the document's
 * examples or from a live system. A request value carries {@code ${unique}},
 * which the generated test replaces with a per-run suffix, so test data never
 * collides between runs; a mock value is stable.
 */
final class SampleValues {

    static final String UNIQUE = "${unique}";
    private static final int MAX_DEPTH = 6;
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private SampleValues() {
    }

    static JsonNode request(String name, Schema schema) {
        return value(name, schema, true, 0);
    }

    static JsonNode response(String name, Schema schema) {
        return value(name, schema, false, 0);
    }

    private static JsonNode value(String name, Schema schema, boolean request, int depth) {
        if (schema == null || depth > MAX_DEPTH) {
            return JSON.nullNode();
        }
        if (!schema.values().isEmpty()) {
            return JSON.textNode(schema.values().getFirst());
        }
        String type = schema.type() == null ? (schema.properties().isEmpty() ? "string" : "object") : schema.type();
        return switch (type) {
            case "object" -> {
                ObjectNode object = JSON.objectNode();
                for (Map.Entry<String, Schema> property : schema.properties().entrySet()) {
                    object.set(property.getKey(), value(property.getKey(), property.getValue(), request, depth + 1));
                }
                yield object;
            }
            case "array" -> {
                ArrayNode array = JSON.arrayNode();
                array.add(value(name, schema.items(), request, depth + 1));
                yield array;
            }
            case "integer" -> JSON.numberNode(1);
            case "number" -> JSON.numberNode(1.5);
            case "boolean" -> JSON.booleanNode(true);
            case "null" -> JSON.nullNode();
            default -> JSON.textNode(text(name, schema.format(), request));
        };
    }

    private static String text(String name, String format, boolean request) {
        String suffix = request ? UNIQUE : "1";
        String base = name == null || name.isBlank() ? "value" : name;
        if (format == null) {
            return base + "-" + suffix;
        }
        return switch (format) {
            case "date-time" -> "2026-01-01T00:00:00Z";
            case "date" -> "2026-01-01";
            case "uuid" -> "00000000-0000-4000-8000-000000000001";
            case "email" -> "user-" + suffix + "@example.test";
            case "uri", "url" -> "https://example.test/" + suffix;
            default -> base + "-" + suffix;
        };
    }
}
