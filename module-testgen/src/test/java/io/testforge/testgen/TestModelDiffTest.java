package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;

import io.testforge.api.discovery.ApiChange;
import io.testforge.api.discovery.ApiChange.Impact;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestModelDiffTest {

    private static final String BEFORE = """
            openapi: 3.0.3
            info: {title: tasks, version: '1'}
            paths:
              /tasks:
                get:
                  operationId: listTasks
                  parameters:
                    - {name: status, in: query, schema: {type: string}}
                    - {name: owner, in: query, schema: {type: string}}
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema: {type: array, items: {$ref: '#/components/schemas/Task'}}
                post:
                  operationId: createTask
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required: [title]
                          properties:
                            title: {type: string}
                            note: {type: string}
                  responses:
                    '201':
                      description: Created
                      content:
                        application/json:
                          schema: {$ref: '#/components/schemas/Task'}
              /tasks/{taskId}:
                get:
                  operationId: getTask
                  parameters:
                    - {name: taskId, in: path, required: true, schema: {type: string}}
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema: {$ref: '#/components/schemas/Task'}
                delete:
                  operationId: deleteTask
                  parameters:
                    - {name: taskId, in: path, required: true, schema: {type: string}}
                  responses:
                    '204': {description: Deleted}
            components:
              schemas:
                Task:
                  type: object
                  properties:
                    id: {type: string}
                    title: {type: string}
                    done: {type: boolean}
            """;

    /** The next version of the document: one change of each kind a test of the old one trips over. */
    private static final String AFTER = """
            openapi: 3.0.3
            info: {title: tasks, version: '2'}
            paths:
              /tasks:
                get:
                  operationId: listTasks
                  parameters:
                    - {name: status, in: query, schema: {type: string}}
                    - {name: tenant, in: query, required: true, schema: {type: string}}
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema: {type: array, items: {$ref: '#/components/schemas/Task'}}
                post:
                  operationId: createTask
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required: [title, priority]
                          properties:
                            title: {type: string}
                            priority: {type: integer}
                  responses:
                    '201':
                      description: Created
                      content:
                        application/json:
                          schema: {$ref: '#/components/schemas/Task'}
                    '202': {description: Accepted, queued}
              /tasks/{taskId}:
                get:
                  operationId: getTask
                  parameters:
                    - {name: taskId, in: path, required: true, schema: {type: string}}
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema: {$ref: '#/components/schemas/Task'}
              /tasks/{taskId}/archive:
                post:
                  operationId: archiveTask
                  parameters:
                    - {name: taskId, in: path, required: true, schema: {type: string}}
                  responses:
                    '204': {description: Archived}
            components:
              schemas:
                Task:
                  type: object
                  properties:
                    title: {type: string}
                    done: {type: string}
                    labels: {type: array, items: {type: string}}
            """;

    @Test
    void aChangedDocumentGivesTheBreakingAndRiskyItemsForTests(@TempDir Path dir) throws Exception {
        TestModel before = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", BEFORE);
        TestModel after = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", AFTER);

        List<ApiChange> changes = TestModelDiff.between(before, after);

        assertThat(changes).extracting(ApiChange::toString).contains(
                "BREAKING tasks DELETE /tasks/{taskId}: operation removed: tests that call it fail",
                "BREAKING tasks GET /tasks query parameter tenant: required parameter added: tests that do not send it"
                        + " are refused",
                "BREAKING tasks POST /tasks request body .priority: required property added: bodies written by tests"
                        + " lack it",
                "BREAKING tasks GET /tasks/{taskId} response 200 .id: property removed: captures and invariants that"
                        + " read it fail",
                "BREAKING tasks GET /tasks/{taskId} response 200 .done: type changed boolean -> string",
                "RISKY tasks GET /tasks query parameter owner: parameter removed: tests still send it, and the server"
                        + " may now ignore it",
                "RISKY tasks POST /tasks request body .note: property removed: tests still send it",
                "RISKY tasks POST /tasks response 202: status added: checks written before it do not expect it",
                "SAFE tasks POST /tasks/{taskId}/archive: operation added: no test calls it yet",
                "SAFE tasks GET /tasks/{taskId} response 200 .labels: property added");
        // worst first, so a report reads from the top
        assertThat(changes.getFirst().impact()).isEqualTo(Impact.BREAKING);
        assertThat(changes.getLast().impact()).isEqualTo(Impact.SAFE);
        assertThat(TestModelDiff.breaking(changes)).allMatch(change -> change.impact() == Impact.BREAKING);
    }

    @Test
    void theSameDocumentChangesNothing(@TempDir Path dir) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", BEFORE);

        assertThat(TestModelDiff.between(model, TestModelJson.read(TestModelJson.write(model)))).isEmpty();
    }
}
