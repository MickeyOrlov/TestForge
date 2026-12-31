package io.testforge.api.explorer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compares a real response with the one its own document promises.
 *
 * <p>Five questions, chosen because they are the ones that actually differ in
 * practice: is this status documented at all, is the media type one of the
 * declared ones, are the required fields there, are there fields nobody
 * declared, and does every value have a type the schema allows.
 *
 * <p>Written against the OpenAPI model rather than delegating to
 * {@code module-contract}'s JSON Schema engine on purpose. Two of these
 * findings are not JSON Schema questions: an undocumented status lives above
 * the schema, and an undeclared field is invisible to a validator because real
 * documents virtually never set {@code additionalProperties: false}. Reaching
 * for the engine would also mean converting OpenAPI's dialect first.
 * {@code module-contract} remains the right tool when a project wants full
 * schema validation of a specific payload; this is the breadth-first pass.
 */
public class ResponseContractChecker {

    private final ObjectMapper objectMapper;

    public ResponseContractChecker(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<ContractMismatch> check(ExplorableOperation operation, RuntimeExchange exchange) {
        List<ContractMismatch> mismatches = new ArrayList<>();

        ApiResponse declared = declaredResponse(operation.operation().getResponses(), exchange.status());
        if (declared == null) {
            mismatches.add(ContractMismatch.response(MismatchKind.UNDOCUMENTED_STATUS,
                    "status %d is not declared for %s".formatted(exchange.status(), operation.key())));
            return List.copyOf(mismatches);
        }

        Map<String, MediaType> content = declared.getContent();
        if (content == null || content.isEmpty()) {
            // a documented status with no body declaration — nothing further to check
            return List.copyOf(mismatches);
        }

        MediaType mediaType = matchingMediaType(content, exchange.contentType());
        if (mediaType == null) {
            mismatches.add(ContractMismatch.response(MismatchKind.UNEXPECTED_CONTENT_TYPE,
                    "got %s, document declares %s".formatted(
                            exchange.contentType() == null || exchange.contentType().isBlank()
                                    ? "no content type" : exchange.contentType(),
                            String.join(", ", content.keySet()))));
            return List.copyOf(mismatches);
        }

        Schema<?> schema = mediaType.getSchema();
        if (schema == null || !isJson(exchange.contentType())) {
            return List.copyOf(mismatches);
        }

        JsonNode body;
        try {
            body = objectMapper.readTree(exchange.responseBody() == null ? "" : exchange.responseBody());
        } catch (Exception e) {
            // never the parser's message: it quotes the body, and this detail goes into the reports
            mismatches.add(ContractMismatch.response(MismatchKind.MALFORMED_BODY,
                    "declared as JSON but could not be parsed"));
            return List.copyOf(mismatches);
        }
        if (body == null || body.isMissingNode()) {
            return List.copyOf(mismatches);
        }

        walk(schema, body, "$", mismatches, new LinkedHashSet<>(), 0);
        return List.copyOf(mismatches);
    }

    /**
     * Whether the document says anything about this response's JSON body. An absent
     * or empty schema ({@code {}}, what FastAPI emits for a handler without a return
     * type) accepts every body, so {@link #check} finding nothing proves nothing.
     */
    public boolean describesBody(ExplorableOperation operation, RuntimeExchange exchange) {
        ApiResponse declared = declaredResponse(operation.operation().getResponses(), exchange.status());
        if (declared == null || declared.getContent() == null || !isJson(exchange.contentType())) {
            return false;
        }
        MediaType mediaType = matchingMediaType(declared.getContent(), exchange.contentType());
        Schema<?> schema = mediaType == null ? null : mediaType.getSchema();
        return schema != null && (schema.get$ref() != null || schema.getType() != null
                || notEmpty(schema.getTypes()) || notEmpty(schema.getAllOf()) || notEmpty(schema.getAnyOf())
                || notEmpty(schema.getOneOf()) || notEmpty(schema.getRequired()) || notEmpty(schema.getEnum())
                || (schema.getProperties() != null && !schema.getProperties().isEmpty()));
    }

    private static boolean notEmpty(java.util.Collection<?> values) {
        return values != null && !values.isEmpty();
    }

    /** Exact status first, then the document's {@code default} response. */
    private ApiResponse declaredResponse(ApiResponses responses, int status) {
        if (responses == null) {
            return null;
        }
        ApiResponse exact = responses.get(String.valueOf(status));
        if (exact != null) {
            return exact;
        }
        // 2XX-style wildcards are legal in OpenAPI 3.1 and appear in the wild
        ApiResponse wildcard = responses.get(status / 100 + "XX");
        return wildcard != null ? wildcard : responses.get("default");
    }

    /**
     * The declaration covering this response, or {@code null} when none does.
     *
     * <p>A document may declare a media <em>range</em> rather than one type, and
     * the range is what springdoc emits for any handler that does not set
     * {@code produces} — so treating it as a literal string made every operation
     * of a stock Spring service report an unexpected content type.
     *
     * <p>Exact declarations are matched first and ranges only afterwards: a
     * document that declares both {@code application/json} and a range must be
     * checked against the schema of the specific one, not whichever the parser
     * happened to put first.
     */
    private MediaType matchingMediaType(Map<String, MediaType> content, String contentType) {
        if (contentType == null) {
            return null;
        }
        String base = contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, MediaType> entry : content.entrySet()) {
            if (entry.getKey().trim().toLowerCase(Locale.ROOT).equals(base)) {
                return entry.getValue();
            }
        }
        for (Map.Entry<String, MediaType> entry : content.entrySet()) {
            if (rangeCovers(entry.getKey().trim().toLowerCase(Locale.ROOT), base)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Whether a declared media range covers an actual media type. Only the two
     * shapes RFC 9110 defines are honoured: {@code *}{@code /}{@code *}, and a
     * concrete type with a wildcard subtype. A wildcard type with a concrete
     * subtype is not a media range and matches nothing.
     *
     * @param declared the declared key, already trimmed and lower-cased
     * @param base     the actual media type with parameters stripped
     */
    private static boolean rangeCovers(String declared, String base) {
        int baseSlash = base.indexOf('/');
        if (baseSlash <= 0) {
            // no usable type/subtype: keep the previous behaviour of not matching,
            // so a blank or malformed content type is still reported
            return false;
        }
        if (declared.equals("*/*")) {
            return true;
        }
        int declaredSlash = declared.indexOf('/');
        if (declaredSlash <= 0 || !declared.endsWith("/*")) {
            return false;
        }
        return declared.substring(0, declaredSlash).equals(base.substring(0, baseSlash));
    }

    private boolean isJson(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json");
    }

    private void walk(Schema<?> schema, JsonNode node, String path,
                      List<ContractMismatch> mismatches, Set<String> reported, int depth) {

        if (schema == null || depth > 20) {
            return;
        }
        if (node.isNull() && Schemas.nullable(schema)) {
            return;
        }
        // For OpenAPI 3.1 the parser gives a composed schema the type "object" whatever its
        // parts are, so the parts are asked before the type is.
        List<Schema> alternatives = Schemas.alternatives(schema);
        if (!alternatives.isEmpty()) {
            walkAlternatives(alternatives, node, path, mismatches, reported, depth);
            return;
        }
        if (notEmpty(schema.getAllOf()) && (schema.getProperties() == null || schema.getProperties().isEmpty())) {
            for (Schema<?> part : schema.getAllOf()) {
                // no part knows the fields its siblings declare
                walkSeparately(part, node, path, depth).stream()
                        .filter(mismatch -> mismatch.kind() != MismatchKind.UNDOCUMENTED_FIELD)
                        .forEach(mismatch -> report(mismatches, reported, mismatch));
            }
            return;
        }
        if (node.isNull()) {
            report(mismatches, reported, ContractMismatch.at(MismatchKind.INCOMPATIBLE_FIELD_TYPE, path,
                    "null is not permitted here"));
            return;
        }

        String type = Schemas.type(schema);
        if (type != null && !compatible(type, node)
                && (schema.getTypes() == null || schema.getTypes().stream().noneMatch(one -> compatible(one, node)))) {
            report(mismatches, reported, ContractMismatch.at(MismatchKind.INCOMPATIBLE_FIELD_TYPE, path,
                    "declared %s, got %s".formatted(type, node.getNodeType().name().toLowerCase(Locale.ROOT))));
            return;
        }

        if (node.isArray()) {
            Schema<?> items = schema.getItems();
            // every element is checked, but findings collapse onto one path:
            // a hundred bad elements are one defect, not a hundred report lines
            node.forEach(element -> walk(items, element, path + "[]", mismatches, reported, depth + 1));
            return;
        }
        if (node.isObject()) {
            walkObject(schema, node, path, mismatches, reported, depth);
        }
    }

    /** One fitting alternative is enough. When only one could fit, its own findings are the useful ones. */
    private void walkAlternatives(List<Schema> alternatives, JsonNode node, String path,
                                  List<ContractMismatch> mismatches, Set<String> reported, int depth) {
        List<List<ContractMismatch>> findings = new ArrayList<>();
        for (Schema<?> alternative : alternatives) {
            List<ContractMismatch> found = walkSeparately(alternative, node, path, depth);
            if (found.isEmpty()) {
                return;
            }
            if (!"null".equals(Schemas.type(alternative))) {
                findings.add(found);
            }
        }
        if (findings.size() == 1) {
            findings.getFirst().forEach(mismatch -> report(mismatches, reported, mismatch));
            return;
        }
        report(mismatches, reported, ContractMismatch.at(MismatchKind.INCOMPATIBLE_FIELD_TYPE, path,
                "%s fits none of the %d declared alternatives".formatted(
                        node.getNodeType().name().toLowerCase(Locale.ROOT), alternatives.size())));
    }

    private List<ContractMismatch> walkSeparately(Schema<?> schema, JsonNode node, String path, int depth) {
        List<ContractMismatch> found = new ArrayList<>();
        walk(schema, node, path, found, new LinkedHashSet<>(), depth + 1);
        return found;
    }

    private void walkObject(Schema<?> schema, JsonNode node, String path,
                            List<ContractMismatch> mismatches, Set<String> reported, int depth) {

        Map<String, Schema> properties = schema.getProperties();
        if (properties == null || properties.isEmpty()) {
            return;
        }

        List<String> required = schema.getRequired() == null ? List.of() : schema.getRequired();
        for (String name : required) {
            if (!node.has(name)) {
                report(mismatches, reported, ContractMismatch.at(MismatchKind.MISSING_REQUIRED_FIELD,
                        child(path, name), "declared required but absent"));
            }
        }

        node.properties().forEach(entry -> {
            Schema<?> property = properties.get(entry.getKey());
            String childPath = child(path, entry.getKey());
            if (property == null) {
                if (!allowsAdditional(schema)) {
                    report(mismatches, reported, ContractMismatch.at(MismatchKind.UNDOCUMENTED_FIELD,
                            childPath, "returned but not declared in the response schema"));
                }
                return;
            }
            walk(property, entry.getValue(), childPath, mismatches, reported, depth + 1);
        });
    }

    /** A schema that explicitly opts into extra properties is not lying when it returns them. */
    private boolean allowsAdditional(Schema<?> schema) {
        Object additional = schema.getAdditionalProperties();
        if (additional instanceof Boolean allowed) {
            return allowed;
        }
        return additional != null;
    }

    private boolean compatible(String type, JsonNode node) {
        return switch (type) {
            case "string" -> node.isTextual();
            case "integer" -> node.isIntegralNumber();
            case "number" -> node.isNumber();
            case "boolean" -> node.isBoolean();
            case "array" -> node.isArray();
            case "object" -> node.isObject();
            case "null" -> node.isNull();
            default -> true;
        };
    }

    private String child(String parent, String field) {
        if (field.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            return parent + "." + field;
        }
        return parent + "['" + field.replace("\\", "\\\\").replace("'", "\\'") + "']";
    }

    private void report(List<ContractMismatch> mismatches, Set<String> reported, ContractMismatch mismatch) {
        if (reported.add(mismatch.kind() + " " + mismatch.location())) {
            mismatches.add(mismatch);
        }
    }
}
