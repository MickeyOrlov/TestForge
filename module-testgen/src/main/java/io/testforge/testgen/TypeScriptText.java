package io.testforge.testgen;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Model text made safe as TypeScript: names, file names and string literals. The model comes
 * from documents, so every name and path is input, never code.
 */
final class TypeScriptText {

    /** Reserved and strict-mode words, and globals a test uses; a name from a document never becomes one. */
    private static final Set<String> RESERVED = Set.of(
            "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else",
            "enum", "export", "extends", "false", "finally", "for", "function", "if", "import", "in", "instanceof",
            "new", "null", "return", "super", "switch", "this", "throw", "true", "try", "typeof", "var", "void",
            "while", "with", "as", "implements", "interface", "let", "package", "private", "protected", "public",
            "static", "yield", "any", "boolean", "constructor", "declare", "get", "module", "require", "number",
            "set", "string", "symbol", "type", "from", "of", "async", "await", "arguments", "eval", "undefined",
            "NaN", "Infinity", "globalThis", "process", "console", "JSON", "Object", "Array", "String", "Number",
            "Error", "Promise", "Record", "unknown", "never", "object", "bigint");

    private TypeScriptText() {
    }

    /** {@code create_task}, {@code create-task} and {@code CreateTask} all become {@code createTask}. */
    static String name(String value) {
        StringBuilder out = new StringBuilder();
        for (String part : parts(value)) {
            out.append(out.isEmpty() ? part : Character.toUpperCase(part.charAt(0)) + part.substring(1));
        }
        if (out.isEmpty()) {
            out.append("generated");
        }
        if (Character.isDigit(out.charAt(0))) {
            out.insert(0, "n");
        }
        String result = out.toString();
        return RESERVED.contains(result) ? result + "Value" : result;
    }

    /** {@code tasks.lifecycle} and {@code TasksLifecycle} both become {@code tasks-lifecycle}. */
    static String fileName(String value) {
        String joined = String.join("-", parts(value));
        return joined.isEmpty() ? "generated" : joined;
    }

    private static List<String> parts(String value) {
        String spaced = value == null ? "" : value.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
        List<String> parts = new ArrayList<>();
        for (String part : spaced.split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) {
                parts.add(part.toLowerCase(Locale.ROOT));
            }
        }
        return parts;
    }

    /**
     * A string literal in double quotes, ASCII only: anything outside printable ASCII becomes a
     * {@code \}{@code uXXXX} escape of its UTF-16 units, so no character of a document can end the
     * string, the line or the file's encoding. Double quotes are not a template literal: {@code ${…}}
     * in a document stays text.
     */
    static String literal(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c >= 0x20 && c < 0x7f) {
                        out.append(c);
                    } else {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
