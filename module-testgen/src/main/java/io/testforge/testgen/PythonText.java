package io.testforge.testgen;

import java.util.Locale;
import java.util.Set;

/**
 * Model text made safe as Python: names and string literals. The model comes
 * from documents, so every name and path is input, never code.
 */
final class PythonText {

    /** Keywords and the soft keywords; a name from a document never becomes one. */
    private static final Set<String> KEYWORDS = Set.of(
            "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class", "continue",
            "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in",
            "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield",
            "match", "case", "type", "_");

    private PythonText() {
    }

    /** {@code createTask}, {@code create-task} and {@code CreateTask} all become {@code create_task}. */
    static String name(String value) {
        String spaced = value == null ? "" : value.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
        StringBuilder out = new StringBuilder();
        for (String part : spaced.split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) {
                if (!out.isEmpty()) {
                    out.append('_');
                }
                out.append(part.toLowerCase(Locale.ROOT));
            }
        }
        if (out.isEmpty()) {
            out.append("generated");
        }
        if (Character.isDigit(out.charAt(0))) {
            out.insert(0, "n_");
        }
        String result = out.toString();
        return KEYWORDS.contains(result) ? result + "_value" : result;
    }

    /**
     * A Python string literal in double quotes, ASCII only: anything outside
     * printable ASCII becomes an escape, so no character of a document can end
     * the string, the line or the file's encoding.
     */
    static String literal(String value) {
        StringBuilder out = new StringBuilder("\"");
        value.codePoints().forEach(c -> {
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c >= 0x20 && c < 0x7f) {
                        out.append((char) c);
                    } else if (c <= 0xff) {
                        out.append(String.format(Locale.ROOT, "\\x%02x", c));
                    } else if (c <= 0xffff) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", c));
                    } else {
                        out.append(String.format(Locale.ROOT, "\\U%08x", c));
                    }
                }
            }
        });
        return out.append('"').toString();
    }
}
