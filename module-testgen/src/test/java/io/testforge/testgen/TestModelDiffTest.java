package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;

import io.testforge.api.discovery.ApiChange;
import io.testforge.api.discovery.ApiChange.Impact;
import io.testforge.testgen.TestModel.Load;
import io.testforge.testgen.TestModel.MixEntry;
import io.testforge.testgen.TestModel.Plan;
import io.testforge.testgen.TestModel.ServiceLevel;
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

    // ---------------------------------------------------------------- load

    private static final Load LOAD = new Load(
            List.of(new MixEntry("tasks.listTasks", 3), new MixEntry("tasks.tasks-lifecycle", 1)),
            new Plan(List.of(5.0, 10.0, 20.0), 20, 5), new ServiceLevel(500, 0.01, 0.95));

    private static List<String> load(Path dir, Load before, Load after) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", BEFORE);
        return TestModelDiff.between(K6LoadEmitterTest.withLoad(model, before),
                K6LoadEmitterTest.withLoad(model, after)).stream().map(ApiChange::toString).toList();
    }

    private static Load mix(MixEntry... entries) {
        return new Load(List.of(entries), LOAD.plan(), LOAD.serviceLevel());
    }

    @Test
    void aLooserLevelOrALighterPlanIsSaidBecauseItTurnsARedRunGreen(@TempDir Path dir) throws Exception {
        String green = ": settings already written keep the old one, and a red run can turn green under the new one";

        assertThat(load(dir, LOAD, new Load(LOAD.mix(), new Plan(List.of(5.0, 10.0), 10, 5),
                new ServiceLevel(800, 0.05, 0.8)))).containsExactly(
                "RISKY load plan rates: lighter 5,10,20 -> 5,10 iterations/s" + green,
                "RISKY load plan stepHoldSeconds: lighter 20 -> 10" + green,
                "RISKY load serviceLevel maxErrorRate: looser 0.01 -> 0.05" + green,
                "RISKY load serviceLevel maxP95Millis: looser 500 -> 800" + green,
                "RISKY load serviceLevel minDelivered: looser 0.95 -> 0.8" + green);
    }

    @Test
    void aStricterLevelOrAHeavierPlanIsSaidBecauseOldSettingsPassTheOldOne(@TempDir Path dir) throws Exception {
        String old = ": settings already written keep the old one, and pass what is no longer enough";

        assertThat(load(dir, LOAD, new Load(LOAD.mix(), new Plan(List.of(5.0, 10.0, 40.0), 60, 5),
                new ServiceLevel(300, 0.001, 0.99)))).containsExactly(
                "RISKY load plan rates: heavier 5,10,20 -> 5,10,40 iterations/s" + old,
                "RISKY load plan stepHoldSeconds: heavier 20 -> 60" + old,
                "RISKY load serviceLevel maxErrorRate: stricter 0.01 -> 0.001" + old,
                "RISKY load serviceLevel maxP95Millis: stricter 500 -> 300" + old,
                "RISKY load serviceLevel minDelivered: stricter 0.95 -> 0.99" + old);
    }

    @Test
    void otherStepsToTheSamePeakAndAnotherRampAreNeitherLighterNorHeavier(@TempDir Path dir) throws Exception {
        assertThat(load(dir, LOAD, new Load(LOAD.mix(), new Plan(List.of(10.0, 20.0), 20, 1), LOAD.serviceLevel())))
                .containsExactly(
                        "RISKY load plan rampSeconds: changed 5 -> 1: a script already written ramps as before",
                        "RISKY load plan rates: other steps to the same peak 5,10,20 -> 10,20 iterations/s: settings"
                                + " already written keep the old ones, and the two runs' steps do not compare");
    }

    @Test
    void theMixIsComparedByItsChainsAndTheirShares(@TempDir Path dir) throws Exception {
        MixEntry list = new MixEntry("tasks.listTasks", 3);
        String another = ": a script already written keeps the old share, so its capacity is that of another mix";

        assertThat(load(dir, LOAD, mix(new MixEntry("tasks.listTasks", 1), new MixEntry("tasks.tasks-lifecycle", 1))))
                .containsExactly("RISKY load mix tasks.listTasks: share changed 3 of 4 -> 1 of 2" + another,
                        "RISKY load mix tasks.tasks-lifecycle: share changed 1 of 4 -> 1 of 2" + another);
        assertThat(load(dir, LOAD, mix(list))).containsExactly(
                "RISKY load mix tasks.tasks-lifecycle: removed from the mix: a script already written still sends it");
        assertThat(load(dir, mix(list), LOAD)).containsExactly("SAFE load mix tasks.tasks-lifecycle: added to the mix"
                + " with 1 of 4: no script already written sends it");
        // weights are relative; neither the order nor an entry the emitter never runs is a change
        assertThat(load(dir, LOAD, mix(new MixEntry("tasks.tasks-lifecycle", 2), new MixEntry("tasks.listTasks", 6),
                new MixEntry("tasks.listTasks", 9), new MixEntry("tasks.other", 0)))).isEmpty();
    }

    /** The chain keeps its id while the document gives it another call: the same share is of other requests. */
    @Test
    void aMixedChainThatMakesOtherCallsIsSaid(@TempDir Path dir) throws Exception {
        TestModel before = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", BEFORE);
        TestModel after = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", BEFORE.replace("delete:", "put:"));

        assertThat(TestModelDiff.between(K6LoadEmitterTest.withLoad(before, LOAD),
                K6LoadEmitterTest.withLoad(after, LOAD))).extracting(ApiChange::toString).contains(
                "RISKY load mix tasks.tasks-lifecycle: calls changed POST /tasks, GET /tasks/{taskId}, DELETE"
                        + " /tasks/{taskId} -> POST /tasks, GET /tasks/{taskId}, PUT /tasks/{taskId}: a script"
                        + " already written sends the old ones");
    }

    @Test
    void aSectionThatAppearsOrGoesIsSaidAndAnAbsentOneIsNot(@TempDir Path dir) throws Exception {
        Load bare = new Load(LOAD.mix(), null, null);

        assertThat(load(dir, null, null)).isEmpty();
        assertThat(load(dir, LOAD, LOAD)).isEmpty();
        assertThat(load(dir, null, LOAD)).containsExactly(
                "SAFE load: section added: no script was written from a model without one");
        assertThat(load(dir, LOAD, null)).containsExactly(
                "RISKY load: section removed: a script already written still runs, with no plan here to hold it to");
        // a model edited by hand may lack a part; the comparison still answers
        assertThat(load(dir, LOAD, bare)).containsExactly(
                "RISKY load plan: no longer described: settings already written keep the old one",
                "RISKY load serviceLevel: no longer described: settings already written keep the old one");
        assertThat(load(dir, bare, LOAD)).containsExactly(
                "RISKY load plan: now described: settings already written may hold another one",
                "RISKY load serviceLevel: now described: settings already written may hold another one");
    }
}
