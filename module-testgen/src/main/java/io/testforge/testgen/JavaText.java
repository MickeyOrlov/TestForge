package io.testforge.testgen;

import java.util.Locale;
import java.util.Set;

/**
 * Model text made safe as Java: identifiers, string literals, Javadoc. The
 * model comes from documents, so every name and path is input, never code.
 */
final class JavaText {

    private static final Set<String> KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "record", "return", "sealed", "short", "static", "strictfp", "super", "switch",
            "synchronized", "this", "throw", "throws", "transient", "try", "var", "void",
            "volatile", "while", "yield", "true", "false", "null", "_");

    private JavaText() {
    }

    static String type(String value) {
        StringBuilder out = new StringBuilder();
        String spaced = value == null ? "" : value.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
        for (String part : spaced.split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) {
                out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
        }
        if (out.isEmpty()) {
            out.append("Generated");
        }
        if (!Character.isJavaIdentifierStart(out.charAt(0))) {
            out.insert(0, 'N');
        }
        return out.toString();
    }

    static String member(String value) {
        String type = type(value);
        String result = Character.toLowerCase(type.charAt(0)) + type.substring(1);
        return KEYWORDS.contains(result) ? result + "Value" : result;
    }

    static boolean validPackage(String name) {
        if (name == null || !name.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
            return false;
        }
        for (String segment : name.split("\\.")) {
            if (KEYWORDS.contains(segment)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A Java string literal, quotes included. Control characters become octal
     * escapes, never unicode escapes: the compiler decodes {@code \}{@code u}
     * before it reads a literal, so one could end the string.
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
                    if (c < 0x20 || c == 0x7f) {
                        out.append(String.format(Locale.ROOT, "\\%03o", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    /** Text inside a Javadoc comment: cannot end the comment, open a tag, or smuggle a unicode escape. */
    static String javadoc(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\\", "&#92;")
                .replace("*/", "*&#47;")
                .replace("/*", "&#47;*")
                .replace("@", "&#64;")
                .replace("{", "&#123;")
                .replace("}", "&#125;")
                .replace("\r", "")
                .replace("\n", " ");
    }
}
