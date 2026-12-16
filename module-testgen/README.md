# module-testgen

Draft tests from an OpenAPI document — part 2 of the console spec (#187): a
language-neutral **test model**, what changed in it **for tests**, and the
**Java target**, JUnit 5 tests over the TestForge modules with a WireMock mock
to run them offline.

Generated is not verified. A generated test carries review markers that fail
until a person fills them in; it never counts as coverage, and regeneration
never overwrites a test the team already has.

## The test model

`test-model.json` says what to test, never how a language says it. It holds no
observed values and no credentials, and validates against
[`test-model.schema.json`](src/main/resources/io/testforge/testgen/test-model.schema.json)
(`TestModelJson.SCHEMA_RESOURCE`), so a program in any language can read it.

| Section | What it holds |
|---|---|
| `provenance` | the generator and every source: `openapi` (a spec of `forge.api-discovery.specs`), `recipe` / `scenario` (from `./forge`), `manual` |
| `api` | the operations: method, path template, parameters, request body, documented responses; schemas as types only |
| `chains` | one generated test each: steps, a cleanup, captures (`/id` of the created object) and bindings (`taskId` ← that capture) |
| `roles` | the role chains act as; the token is configured, never stored |
| `inputs` | values no step produced: synthetic placeholders shaped by the schema, `${unique}` for a per-run suffix; `needsReview` when only a person can say which object |
| `checks` | per step: `expectedStatuses` (empty until reviewed), `documentedStatuses` (for the reviewer), `invariants` (a response value equals a capture) |
| `mocks` | one WireMock stub per operation, answering what the document promises |
| `review` | per chain `ready`, `needs_review` (with what to fill in) or `blocked` (an emitter skips it) |

What the builder infers from a document, and nothing more: a `POST` on a
collection whose created object carries an id becomes a chain — create, then
`GET` / `PUT` / `PATCH` on the item with the captured id, and its `DELETE` as
cleanup. Every other operation is a chain of its own. A `load` section arrives
with the k6 target (E4).

## What changed for tests

`TestModelDiff.between(before, after)` compares two models, as
`module-api-codegen`'s `surface.json` does for Java clients but for any target:

```text
BREAKING tasks DELETE /tasks/{taskId}: operation removed: tests that call it fail
BREAKING tasks POST /tasks request body .priority: required property added: bodies written by tests lack it
BREAKING tasks GET /tasks/{taskId} response 200 .id: property removed: captures and invariants that read it fail
RISKY tasks POST /tasks response 202: status added: checks written before it do not expect it
RISKY tasks GET /tasks query parameter owner: parameter removed: tests still send it, and the server may now ignore it
SAFE tasks POST /tasks/{taskId}/archive: operation added: no test calls it yet
```

## The Java target

`new JavaJunitEmitter("com.example.tests").emit(model, dir)` writes:

```text
dir/
  src/test/java/com/example/tests/
    TestForgeGeneratedTests.java       scaffold, once: the Spring context (core, http, auth)
    TasksLifecycleTest.java            one per chain, once: the team's from then on
  src/test/resources/
    testforge-generated.properties     scaffold, once: forge.http.base-url=${TESTFORGE_BASE_URL}, roles
  generated/                           replaced on every run
    test-model.json
    wiremock/mappings/*.json           the generated mock
```

Then `javac` compiles everything under `src/test/java`, kept files included;
output that does not compile fails the generation (`EmitReport.compiled()`,
`errors()` as `file:line: message`). A test calls `ApiClient` for every step,
acts as the chain's role with `@AsUser`, sends synthetic bodies made unique per
run, captures ids before any check can stop it, and removes what it created
however it ended — a failing cleanup is added to the step's failure, never
hides it. An unreviewed check is a marker:

```java
review("expected status of POST /api/v1/tasks (documented: 201)");
```

which fails with `TESTFORGE-REVIEW …` until a person replaces it with the
status the system must answer — in the test, or in the model's `checks`
before the test is first written. Names and paths from the document reach the
code only as escaped literals and Javadoc entities.

The generated tests read the target from `TESTFORGE_BASE_URL` and the run id
from `TESTFORGE_RUN_ID`; a role's token from `TESTFORGE_ROLE_<ROLE>_TOKEN`.
Against the generated mock:

```java
new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1")
        .usingFilesUnderDirectory(dir.resolve("generated/wiremock").toString()));
```

Paths are the document's path templates; when the document's server URL has a
base path, it belongs in `TESTFORGE_BASE_URL`.

## Configuration

```yaml
forge:
  api-discovery:
    specs:
      tasks:
        location: classpath:/openapi/tasks.yaml
  testgen:
    enabled: true
    output-dir: build/testgen            # <output-dir>/<spec>/test-model.json and java-junit/
    base-package: com.example.tests.generated
    role: owner                          # optional; unset, chains act as the default role
    specs: []                            # empty = every spec above
    check: true                          # javac after writing
    model-baseline-dir:                  # <spec>/test-model.json of the last accepted generation; unset = previous run
    fail-on-breaking-changes: false
```

```java
@Autowired TestgenRunner testgen;

@Test
void generate() {
    testgen.assertGenerated();   // fails when a document cannot be read or the output does not compile
}
```

`report.md` in the output directory lists per spec the review status, what was
written and kept, the compile result and what changed for tests. Promoting a
baseline is copying the new `test-model.json` into `model-baseline-dir` in a
reviewed change, never a side effect of generation.

The runner reads documents only; it sends no request to any system. The
template engine is JMustache —
[docs/toolbox-decisions.md §4](../docs/toolbox-decisions.md#4-the-template-engine-of-the-test-emitters-187-e0).

## Limits of format version 1

- Bodies are JSON; a chain with another request content type is `blocked`.
- The Java target calls `ApiClient` directly; generated typed clients of `module-api-codegen` are not used yet.
- Bindings come from captures or inputs; values inside a body are not bound from earlier responses.
- Python, TypeScript and k6 targets (E2–E4) and `testforge run` with the recording proxy (R1) are not built.

The example is `TestGenerationExampleTest`: it generates from
`write-chain-demo.yaml`, compiles, runs the draft in its own JVM against the
generated mock (it fails on its review markers and still cleans up), then
runs the reviewed chain green.
