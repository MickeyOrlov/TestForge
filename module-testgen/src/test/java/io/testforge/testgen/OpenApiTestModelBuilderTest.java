package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import io.testforge.api.discovery.ApiSpecSource;
import io.testforge.api.discovery.OpenApiSpecParser;
import io.testforge.testgen.OpenApiTestModelBuilder.SpecDocument;
import io.testforge.testgen.TestModel.Review;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpenApiTestModelBuilderTest {

    static TestModel model(String spec, String role) {
        String location = "classpath:openapi/" + spec + ".yaml";
        return new OpenApiTestModelBuilder().build(
                new SpecDocument(spec, location, new OpenApiSpecParser().parse(new ApiSpecSource(spec, location))),
                role);
    }

    static TestModel fromYaml(Path dir, String spec, String yaml) throws Exception {
        Path file = dir.resolve(spec + ".yaml");
        Files.writeString(file, yaml);
        String location = file.toString();
        return new OpenApiTestModelBuilder().build(
                new SpecDocument(spec, location, new OpenApiSpecParser().parse(new ApiSpecSource(spec, location))),
                null);
    }

    static JsonSchema schema() throws Exception {
        try (InputStream in = TestModelJson.class.getClassLoader().getResourceAsStream(TestModelJson.SCHEMA_RESOURCE)) {
            assertThat(in).as("the schema ships in the jar").isNotNull();
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(in);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"write-chain-demo", "demo-api", "lab-shop"})
    void theReferenceDocumentsGiveAModelThatValidates(String spec) throws Exception {
        TestModel model = model(spec, "owner");

        assertThat(schema().validate(TestModelJson.tree(model))).isEmpty();
        // what was written reads back as the same model
        assertThat(TestModelJson.read(TestModelJson.write(model))).isEqualTo(model);
    }

    @Test
    void aCreatedObjectsIdChainsTheItemOperationsAndItsDeleteCleansUp() {
        TestModel model = model("write-chain-demo", "owner");

        assertThat(model.provenance().sources()).singleElement().satisfies(source -> {
            assertThat(source.kind()).isEqualTo("openapi");
            assertThat(source.id()).isEqualTo("write-chain-demo");
        });
        assertThat(model.api().operations()).extracting(TestModel.Operation::call)
                .containsExactly("POST /api/v1/tasks", "GET /api/v1/tasks/{taskId}", "DELETE /api/v1/tasks/{taskId}");
        assertThat(model.chains()).singleElement().satisfies(chain -> {
            assertThat(chain.id()).isEqualTo("write-chain-demo.tasks-lifecycle");
            assertThat(chain.role()).isEqualTo("owner");
            assertThat(chain.steps()).extracting(TestModel.Step::operation)
                    .containsExactly("write-chain-demo.createTask", "write-chain-demo.getTask");
            assertThat(chain.steps().getFirst().captures()).containsExactly(new TestModel.Capture("taskId", "/id"));
            assertThat(chain.steps().get(1).bindings())
                    .containsExactly(new TestModel.Binding("path", "taskId", "taskId", null));
            assertThat(chain.cleanup()).extracting(TestModel.Step::operation)
                    .containsExactly("write-chain-demo.deleteTask");
        });
        // the body is synthetic and unique per run, never an example from the document
        assertThat(model.input("write-chain-demo.tasks-lifecycle.0.body")).get().satisfies(input -> {
            assertThat(input.placeholder().path("title").asText()).isEqualTo("title-${unique}");
            assertThat(input.needsReview()).isFalse();
        });
        assertThat(model.mocks()).extracting(TestModel.Mock::status).containsExactly(201, 200, 204);
    }

    @Test
    void generatedIsNotVerifiedExpectedStatusesWaitForAPerson() {
        TestModel model = model("write-chain-demo", null);

        assertThat(model.checks()).allSatisfy(check -> assertThat(check.expectedStatuses()).isEmpty());
        assertThat(model.check("write-chain-demo.tasks-lifecycle.0")).get()
                .extracting(TestModel.Check::documentedStatuses).isEqualTo(List.of("201"));
        assertThat(model.review().status()).isEqualTo(Review.NEEDS_REVIEW);
        assertThat(model.review().items()).singleElement().satisfies(item -> assertThat(item.needs())
                .containsExactly(
                        "expected status of POST /api/v1/tasks (documented: 201)",
                        "expected status of GET /api/v1/tasks/{taskId} (documented: 200)",
                        "expected status of DELETE /api/v1/tasks/{taskId} (documented: 204)"));
        assertThat(model.roles()).isEmpty();
        assertThat(model.chains().getFirst().role()).isNull();
    }

    @Test
    void reviewedChecksMakeTheModelReady() {
        TestModel model = model("write-chain-demo", null);
        TestModel reviewed = new TestModel(model.formatVersion(), model.provenance(), model.api(), model.chains(),
                model.roles(), model.inputs(), model.checks().stream()
                        .map(check -> new TestModel.Check(check.step(),
                                check.documentedStatuses().stream().map(Integer::valueOf).toList(),
                                check.documentedStatuses(), check.invariants()))
                        .toList(), model.mocks(), model.review()).reassessed();

        assertThat(reviewed.review().status()).isEqualTo(Review.READY);
    }

    @Test
    void anIdentifierNoStepProducesIsAPlaceholderThatNeedsReview(@TempDir Path dir) throws Exception {
        TestModel model = fromYaml(dir, "lookup", """
                openapi: 3.0.3
                info: {title: lookup, version: '1'}
                paths:
                  /orders/{orderId}:
                    get:
                      operationId: getOrder
                      parameters:
                        - {name: orderId, in: path, required: true, schema: {type: string}}
                        - {name: Authorization, in: header, required: true, schema: {type: string}}
                        - {name: view, in: query, required: true, schema: {type: string, enum: [short, full]}}
                      responses:
                        '200': {description: OK}
                """);

        assertThat(model.chains()).singleElement().satisfies(chain -> assertThat(chain.steps().getFirst().bindings())
                .as("the credential header is the client's business, never an input")
                .extracting(TestModel.Binding::name).containsExactly("orderId", "view"));
        assertThat(model.input("lookup.getOrder.path.orderId")).get().satisfies(input -> {
            assertThat(input.needsReview()).isTrue();
            assertThat(input.placeholder().asText()).isEqualTo("review-orderId");
        });
        assertThat(model.input("lookup.getOrder.query.view")).get()
                .satisfies(input -> assertThat(input.placeholder().asText()).isEqualTo("short"));
        assertThat(model.review().items().getFirst().needs())
                .contains("value of path parameter orderId for GET /orders/{orderId}");
    }

    @Test
    void aBodyTheJavaTargetCannotSendBlocksItsChain(@TempDir Path dir) throws Exception {
        TestModel model = fromYaml(dir, "upload", """
                openapi: 3.0.3
                info: {title: upload, version: '1'}
                paths:
                  /files:
                    post:
                      operationId: upload
                      requestBody:
                        required: true
                        content:
                          multipart/form-data:
                            schema: {type: object, properties: {file: {type: string, format: binary}}}
                      responses:
                        '201': {description: Created}
                """);

        assertThat(model.review().status()).isEqualTo(Review.BLOCKED);
        assertThat(model.review().items().getFirst().needs().getFirst()).contains("multipart/form-data");
        assertThat(schema().validate(TestModelJson.tree(model))).isEmpty();
    }

    @Test
    void aRecursiveSchemaEndsInsteadOfLoopingForever(@TempDir Path dir) throws Exception {
        TestModel model = fromYaml(dir, "tree", """
                openapi: 3.0.3
                info: {title: tree, version: '1'}
                paths:
                  /nodes:
                    get:
                      operationId: listNodes
                      responses:
                        '200':
                          description: OK
                          content:
                            application/json:
                              schema: {$ref: '#/components/schemas/Node'}
                components:
                  schemas:
                    Node:
                      type: object
                      properties:
                        name: {type: string}
                        children: {type: array, items: {$ref: '#/components/schemas/Node'}}
                """);

        assertThat(schema().validate(TestModelJson.tree(model))).isEmpty();
        assertThat(new ObjectMapper().writeValueAsString(model.mocks().getFirst().body()))
                .contains("\"name\":\"name-1\"");
    }

    @Test
    void aModelOfAnotherFormatVersionIsRefused() {
        assertThatThrownBy(() -> TestModelJson.read("{\"formatVersion\": 2}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("format version 2");
    }
}
