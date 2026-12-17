# module-testgen

Draft tests from an OpenAPI document — part 2 of the console spec (#187): a
language-neutral **test model**, what changed in it **for tests**, and three
targets that render it with a WireMock mock to run them offline: the **Java
target**, JUnit 5 tests over the TestForge modules, the **Python target**,
pytest tests over httpx, and the **TypeScript target**, Playwright Test API
tests — the last two with no TestForge code in their language.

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

## The Python target

`new PythonPytestEmitter(true, "python3").emit(model, dir)` writes the same
model as pytest tests over httpx. Nothing of TestForge runs in Python: the
project needs pytest and httpx and nothing else.

```text
dir/
  pyproject.toml                       scaffold, once: dependencies, pytest and ruff settings
  conftest.py                          scaffold, once: fixtures from TESTFORGE_BASE_URL, TESTFORGE_RUN_ID, role tokens
  tests/test_tasks_lifecycle.py        one per chain, once: the team's from then on
  generated/                           replaced on every run: test-model.json, wiremock/mappings/*.json
```

A test does what the Java one does, in Python's words: `client("owner")`
acts as the chain's role with `TESTFORGE_ROLE_OWNER_TOKEN`, ids are captured
by JSON Pointer before any check can stop the test, and `_cleanup(...)` runs
however the steps ended — a failing cleanup is added to the step's failure as a
note (`add_note`, Python 3.11+), never hides it. An unreviewed check is

```python
_review("expected status of POST /api/v1/tasks (documented: 201)")
```

which fails with `TESTFORGE-REVIEW …` (`pytest.fail`) until a person replaces
it. Names and paths from the document reach the code only as escaped ASCII
literals (`PythonText`).

The target's own check runs over the whole project, kept files included, with
`forge.testgen.python` (default `python3`), isolated (`-I`) and writing no
bytecode or cache:

| Part | Runs when | Fails the generation on |
|---|---|---|
| syntax | an interpreter starts | a file that does not compile |
| import | pytest and httpx are installed for it | `pytest --collect-only` cannot import `conftest.py` or a test module |
| lint | ruff (or pyflakes) is installed for it | the project's ruff rules (`E4`, `E7`, `E9`, `F` as generated) |

A part that could not run is named in `EmitReport.checkSkipped()` and in
`report.md`; `EmitReport.checks()` lists what ran. Without any interpreter the
check is skipped and says why, as `javac` is on a JRE.

Run it against the generated mock, or through the engine's recording proxy
with a `testforge.yml` job (module-run):

```bash
TESTFORGE_BASE_URL=http://127.0.0.1:8080 uv run pytest --junitxml=build/test-results/pytest.xml
```

```yaml
jobs:
  tasks-pytest:
    kind: command
    traffic: active
    targets: ["http://127.0.0.1:8080"]
    command: ["python3", "-m", "pytest", "--junitxml=build/test-results/pytest.xml"]
    run:
      upstream: http://127.0.0.1:8080
      junit: [build/test-results]
      settings: testforge-run.yml      # forge.api-discovery.specs, contract-guard, security.passive
```

## The TypeScript target

`new TypeScriptPlaywrightEmitter(true, "node").emit(model, dir)` writes the
same model as Playwright Test API tests. Nothing of TestForge runs in
TypeScript: the project needs `@playwright/test`, `typescript` and
`@types/node`, and no browser — the tests use Playwright's request context.

```text
dir/
  package.json                         scaffold, once: dev dependencies, `npm test`, `npm run check`
  tsconfig.json                        scaffold, once: strict, no emit, unused names refused
  playwright.config.ts                 scaffold, once: tests/, JUnit XML in build/test-results/playwright.xml
  fixtures.ts                          scaffold, once: fixtures from TESTFORGE_BASE_URL, TESTFORGE_RUN_ID, role tokens
  tests/tasks-lifecycle.spec.ts        one per chain, once: the team's from then on
  generated/                           replaced on every run: test-model.json, wiremock/mappings/*.json
```

A test does what the others do, in TypeScript's words: `client("owner")`
acts as the chain's role with `TESTFORGE_ROLE_OWNER_TOKEN`, ids are captured
by JSON Pointer before any check can stop the test, and `cleanup(...)` runs
however the steps ended — a failing cleanup is appended to the step's error
message, never hides it. Paths are relative (`./api/v1/tasks`), so a base URL
with a path prefix keeps it. An unreviewed check is

```typescript
review("expected status of POST /api/v1/tasks (documented: 201)");
```

which throws `TESTFORGE-REVIEW …` until a person replaces it. Names and paths
from the document reach the code only as escaped ASCII literals in double
quotes, never in a template literal (`TypeScriptText`). A spec file imports
and defines only what it uses, since unused names fail the check.

The target's own check runs over the whole project, kept files included, with
`forge.testgen.node` (default `node`) and the project's own `node_modules`, and
writes nothing into it:

| Part | Runs when | Fails the generation on |
|---|---|---|
| types | `typescript` and `@playwright/test` are in `node_modules` | `tsc --noEmit` with the project's `tsconfig.json`: a type error or an unused name |
| load | the same | `playwright test --list` cannot load the configuration or a spec |

Before `npm install` neither part can run, and the check says so in
`EmitReport.checkSkipped()` and `report.md` instead of passing.

```bash
npm install && TESTFORGE_BASE_URL=http://127.0.0.1:8080 npx playwright test
```

```yaml
jobs:
  tasks-playwright:
    kind: command
    traffic: active
    targets: ["http://127.0.0.1:8080"]
    command: ["npx", "playwright", "test"]
    run:
      upstream: http://127.0.0.1:8080
      junit: [build/test-results]
      settings: testforge-run.yml
```

## Configuration

```yaml
forge:
  api-discovery:
    specs:
      tasks:
        location: classpath:/openapi/tasks.yaml
  testgen:
    enabled: true
    output-dir: build/testgen            # <output-dir>/<spec>/test-model.json and one folder per target
    targets: [java-junit]                # and/or python-pytest, typescript-playwright
    python: python3                      # the Python target's check: a name on the PATH or a path
    node: node                           # the TypeScript target's check: a name on the PATH or a path
    base-package: com.example.tests.generated
    role: owner                          # optional; unset, chains act as the default role
    specs: []                            # empty = every spec above
    check: true                          # the target's own check after writing (javac; Python syntax, import, lint; tsc, playwright --list)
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

`report.md` in the output directory lists per spec the review status, per
target what was written and kept and what its check ran and found, and what
changed for tests. Promoting a
baseline is copying the new `test-model.json` into `model-baseline-dir` in a
reviewed change, never a side effect of generation.

The runner reads documents only; it sends no request to any system. The
template engine is JMustache —
[docs/toolbox-decisions.md §4](../docs/toolbox-decisions.md#4-the-template-engine-of-the-test-emitters-187-e0).

## Limits of format version 1

- Bodies are JSON; a chain with another request content type is `blocked`.
- The Java target calls `ApiClient` directly, the Python target httpx and the TypeScript target
  Playwright's request context; generated typed clients (`module-api-codegen`, a Python or
  TypeScript client generator) are not used yet.
- Bindings come from captures or inputs; values inside a body are not bound from earlier responses.
- The TypeScript target writes API tests only: Playwright's HAR from browser tests is not collected yet.
- The k6 load target (E4) is not built.

The examples:

- `TestGenerationExampleTest` generates the Java target from
  `write-chain-demo.yaml`, compiles, runs the draft in its own JVM against the
  generated mock (it fails on its review markers and still cleans up), then
  runs the reviewed chain green.
- `PythonTestGenerationExampleTest` does the same with pytest in its own
  process, then runs the reviewed chain through `testforge run` and the quality
  gate: functional, contracts and api-coverage PASS. Its live part needs a
  Python with pytest and httpx (`TESTFORGE_PYTHON`, else `python3`); without
  one it is skipped and says so.
- `LabShopPythonFieldIT` (`./gradlew :example-tests:labShopTest`, opt-in) is
  the field run: Python tests generated from
  [`lab-shop.yaml`](src/test/resources/openapi/lab-shop.yaml), the shop of the
  k6 performance lab described from its controllers, reviewed and run through
  `testforge run` against the running shop. Measured in December 2026: two
  tests, three exchanges, functional, contracts, api-coverage and reliability
  PASS, security WARN 97 — the shop sends no `X-Content-Type-Options: nosniff`.
- `TypeScriptTestGenerationExampleTest` and `LabShopTypeScriptFieldIT` do the
  same with Playwright Test. Their live parts need Node.js and
  `TESTFORGE_NODE_MODULES`, a `node_modules` with `typescript`,
  `@playwright/test` and `@types/node`, linked into each generated project as
  `npm install` would fill it; without it they are skipped and say so. Measured
  in December 2026 with TypeScript 7.0 and Playwright 1.66: offline,
  functional, contracts and api-coverage PASS; on the lab shop, two spec files,
  three exchanges, the same numbers as the Python run.
