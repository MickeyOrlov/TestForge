package io.testforge.api.explorer;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.api.discovery.ApiSpecSource;
import io.testforge.api.discovery.OpenApiSpecParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The runtime contract checks: what the service really answered against what
 * its own document promised.
 */
class ResponseContractCheckerTest {

    private final ResponseContractChecker checker = new ResponseContractChecker(new ObjectMapper());

    @Test
    void aMatchingResponseProducesNothing() {
        assertThat(check("getTask", 200, "application/json", """
                {"id":"task-1","title":"Write tests","priority":3}"""))
                .isEmpty();
    }

    @Test
    void nullIsAcceptedWhereTheSchemaDeclaresItNullable() {
        assertThat(check("getTask", 200, "application/json", """
                {"id":"task-1","title":"Write tests","note":null}"""))
                .isEmpty();
    }

    @Test
    void onlyABodyTheDocumentDescribesCountsAsChecked() {
        RuntimeExchange json = exchange(200, "application/json", "{}");

        assertThat(checker.describesBody(ExplorerFixtures.operation("getTask"), json)).isTrue();
        assertThat(checker.describesBody(ExplorerFixtures.operation("getTask"),
                exchange(500, "application/json", "{}"))).isFalse();
        assertThat(checker.describesBody(withSchema(new io.swagger.v3.oas.models.media.Schema<>()), json)).isFalse();
        assertThat(checker.describesBody(withSchema(new io.swagger.v3.oas.models.media.ObjectSchema()), json)).isTrue();
    }

    /** What FastAPI writes for {@code str | None}, a nullable model, a union and an enum with a default. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"paid_at":null}                | -
            {"paid_at":"2026-12-30"}        | -
            {"paid_at":7}                   | $.paid_at: declared string, got number
            {"rider":null}                  | -
            {"rider":{"name":"Ann"}}        | -
            {"rider":{}}                    | $.rider.name: declared required but absent
            {"code":7}                      | -
            {"code":"a"}                    | -
            {"code":true}                   | $.code: boolean fits none of the 2 declared alternatives
            {"pick":"a"}                    | -
            {"pick":7}                      | $.pick: number fits none of the 2 declared alternatives
            {"state":"new"}                 | -
            {"state":null}                  | $.state: null is not permitted here
            {"merged":{"id":"a","x":1}}     | -
            {"merged":{"id":1,"x":1}}       | $.merged.id: declared string, got number
            {"several":7}                   | -
            {"several":true}                | $.several: declared string, got boolean
            """)
    void composedSchemasAreCheckedByTheirParts(String body, String expected, @TempDir Path directory) throws Exception {
        Path spec = Files.writeString(directory.resolve("composed.json"), """
                {"openapi":"3.1.0","info":{"title":"composed","version":"1"},
                 "paths":{"/o":{"get":{"responses":{"200":{"description":"ok","content":{"application/json":{
                  "schema":{"$ref":"#/components/schemas/Order"}}}}}}}},
                 "components":{"schemas":{
                  "Rider":{"type":"object","required":["name"],"properties":{"name":{"type":"string"}}},
                  "State":{"type":"string","enum":["new","paid"]},
                  "Order":{"type":"object","properties":{
                   "paid_at":{"anyOf":[{"type":"string"},{"type":"null"}]},
                   "rider":{"anyOf":[{"$ref":"#/components/schemas/Rider"},{"type":"null"}]},
                   "code":{"anyOf":[{"type":"string"},{"type":"integer"}]},
                   "pick":{"oneOf":[{"$ref":"#/components/schemas/Rider"},{"type":"string"}]},
                   "state":{"allOf":[{"$ref":"#/components/schemas/State"}]},
                   "merged":{"allOf":[{"type":"object","properties":{"id":{"type":"string"}}},
                                      {"type":"object","properties":{"x":{"type":"integer"}}}]},
                   "several":{"type":["string","integer"]}}}}}}""");
        var api = new OpenApiSpecParser().parse(new ApiSpecSource("composed", spec.toString()));
        var schema = api.getPaths().get("/o").getGet().getResponses().get("200").getContent()
                .get("application/json").getSchema();

        List<String> found = checker.check(withSchema(schema), exchange(200, "application/json", body)).stream()
                .map(mismatch -> mismatch.location() + ": " + mismatch.detail()).toList();

        assertThat(found).isEqualTo("-".equals(expected) ? List.of() : List.of(expected));
    }

    @Test
    void undocumentedStatusIsReported() {
        List<ContractMismatch> mismatches = check("getTask", 500, "application/json", "{}");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNDOCUMENTED_STATUS);
            assertThat(mismatch.detail()).contains("500");
        });
    }

    @Test
    void unexpectedContentTypeIsReported() {
        List<ContractMismatch> mismatches = check("getTask", 200, "text/html", "<html></html>");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNEXPECTED_CONTENT_TYPE);
            assertThat(mismatch.detail()).contains("text/html").contains("application/json");
        });
    }

    @Test
    void missingRequiredFieldIsReported() {
        List<ContractMismatch> mismatches = check("getTask", 200, "application/json", """
                {"id":"task-1"}""");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.MISSING_REQUIRED_FIELD);
            assertThat(mismatch.location()).isEqualTo("$.title");
        });
    }

    @Test
    void undocumentedFieldIsReported() {
        List<ContractMismatch> mismatches = check("getTask", 200, "application/json", """
                {"id":"task-1","title":"Write tests","assignee":"nobody"}""");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNDOCUMENTED_FIELD);
            assertThat(mismatch.location()).isEqualTo("$.assignee");
        });
    }

    @Test
    void incompatibleFieldTypeIsReported() {
        List<ContractMismatch> mismatches = check("getTask", 200, "application/json", """
                {"id":"task-1","title":"Write tests","priority":"high"}""");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.INCOMPATIBLE_FIELD_TYPE);
            assertThat(mismatch.location()).isEqualTo("$.priority");
            assertThat(mismatch.detail()).contains("integer").contains("string");
        });
    }

    @Test
    void bodyThatIsNotTheJsonItClaimsToBeIsReported() {
        List<ContractMismatch> mismatches = check("getTask", 200, "application/json", "sk0123456789 at all");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.MALFORMED_BODY);
            assertThat(mismatch.detail()).as("the body stays out of the report").doesNotContain("sk0123456789");
        });
    }

    @Test
    void findingsInsideArraysCollapseOntoOnePath() {
        List<ContractMismatch> mismatches = check("listTasks", 200, "application/json", """
                {"items":[{"id":"a"},{"id":"b"},{"id":"c"}]}""");

        // three bad elements are one defect in the report, not three lines
        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.MISSING_REQUIRED_FIELD);
            assertThat(mismatch.location()).isEqualTo("$.items[].title");
        });
    }

    @Test
    void aDocumentedStatusWithoutABodyDeclarationIsAccepted() {
        assertThat(check("deleteTask", 204, null, "")).isEmpty();
    }

    // --- declared media ranges -------------------------------------------------
    // springdoc emits a range for any handler without an explicit `produces`, so
    // comparing the declaration as a literal string reported every operation of a
    // stock Spring service as an unexpected content type.

    @Test
    void theFullyOpenRangeCoversAnyActualType() {
        assertThat(checkRange("getWildcardAny", 200, "application/json", """
                {"id":"task-1","title":"Write tests"}"""))
                .isEmpty();
    }

    @Test
    void aSubtypeWildcardCoversItsOwnType() {
        assertThat(checkRange("getWildcardApplication", 200, "application/json", """
                {"id":"task-1","title":"Write tests"}"""))
                .isEmpty();
    }

    @Test
    void aSubtypeWildcardDoesNotCoverADifferentType() {
        List<ContractMismatch> mismatches = checkRange("getWildcardText", 200, "application/json", """
                {"id":"task-1","title":"Write tests"}""");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNEXPECTED_CONTENT_TYPE);
            assertThat(mismatch.detail()).contains("application/json").contains("text/*");
        });
    }

    @Test
    void aRangeStillValidatesTheBodyAgainstItsSchema() {
        List<ContractMismatch> mismatches = checkRange("getWildcardAny", 200, "application/json", """
                {"id":"task-1"}""");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.MISSING_REQUIRED_FIELD);
            assertThat(mismatch.location()).isEqualTo("$.title");
        });
    }

    /**
     * The document declares both {@code application/json} and the open range. The
     * exact declaration owns the schema, so a body valid for it must pass — if the
     * range were picked instead, its schema would demand a field that is not there.
     */
    @Test
    void anExactDeclarationWinsOverARangeInTheSameResponse() {
        assertThat(checkRange("getWildcardPrecedence", 200, "application/json", """
                {"id":"task-1","title":"Write tests"}"""))
                .isEmpty();
    }

    @Test
    void aRangeDoesNotRescueAResponseThatSendsNoContentTypeAtAll() {
        List<ContractMismatch> mismatches = checkRange("getWildcardAny", 200, null, "{}");

        assertThat(mismatches).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNEXPECTED_CONTENT_TYPE);
            assertThat(mismatch.detail()).contains("no content type");
        });
    }

    /**
     * A blank or slash-less content type reaches the range matcher itself, unlike
     * {@code null}, which is refused before it. Both were reported before ranges
     * were understood and both still are: an open range describes what a body
     * would be, not that a response without one is fine.
     */
    @Test
    void aRangeDoesNotCoverABlankOrMalformedContentType() {
        // REST Assured reports a response without Content-Type as "", never null:
        // the guard's message must still say so rather than print "got , …"
        assertThat(checkRange("getWildcardAny", 200, "", "{}"))
                .singleElement()
                .satisfies(mismatch -> {
                    assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNEXPECTED_CONTENT_TYPE);
                    assertThat(mismatch.detail()).startsWith("got no content type, document declares");
                });

        assertThat(checkRange("getWildcardAny", 200, "notamediatype", "{}"))
                .singleElement()
                .satisfies(mismatch ->
                        assertThat(mismatch.kind()).isEqualTo(MismatchKind.UNEXPECTED_CONTENT_TYPE));
    }

    @Test
    void aParameterisedContentTypeIsStillCoveredByARange() {
        assertThat(checkRange("getWildcardAny", 200, "application/json;charset=UTF-8", """
                {"id":"task-1","title":"Write tests"}"""))
                .isEmpty();
    }

    private List<ContractMismatch> checkRange(String operationId, int status, String contentType, String body) {
        RuntimeExchange exchange = new RuntimeExchange(
                Map.of(), null, status, contentType, Map.of(), body, 5L, null);
        return checker.check(ExplorerFixtures.mediaRangeOperation(operationId), exchange);
    }

    private List<ContractMismatch> check(String operationId, int status, String contentType, String body) {
        return checker.check(ExplorerFixtures.operation(operationId), exchange(status, contentType, body));
    }

    private static RuntimeExchange exchange(int status, String contentType, String body) {
        return new RuntimeExchange(Map.of(), null, status, contentType, Map.of(), body, 5L, null);
    }

    private static ExplorableOperation withSchema(io.swagger.v3.oas.models.media.Schema<?> schema) {
        var json = new io.swagger.v3.oas.models.media.Content().addMediaType("application/json",
                new io.swagger.v3.oas.models.media.MediaType().schema(schema));
        var operation = new io.swagger.v3.oas.models.Operation().responses(
                new io.swagger.v3.oas.models.responses.ApiResponses().addApiResponse("200",
                        new io.swagger.v3.oas.models.responses.ApiResponse().content(json)));
        return new ExplorableOperation("demo", "untyped", "GET", "/untyped", false, List.of(), operation);
    }
}
