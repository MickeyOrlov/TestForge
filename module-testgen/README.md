# module-testgen

Draft tests from an OpenAPI document — part 2 of the console spec (#187): a
language-neutral **test model**, what changed in it **for tests**, and the
targets that render it with a WireMock mock to run them offline: the **Java
target**, JUnit 5 tests over the TestForge modules, the **Python target**,
pytest tests over httpx, and the **TypeScript target**, Playwright Test API
tests — the last two with no TestForge code in their language. The **load
target** writes a k6 script for module-load's capacity staircase: k6 makes the
load, TestForge only writes the script and runs it through module-load.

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
| `provenance` | the generator and every source: `openapi` (a spec of `forge.api-discovery.specs`), `recipe` (from `./forge`), `scenario` (from `./forge`, or a [draft of module-security](#drafts-from-module-security)), `manual` |
| `api` | the operations: method, path template, parameters, request body, documented responses; schemas as types only |
| `chains` | one generated test each: steps, a cleanup, captures (`/id` of the created object) and bindings (`taskId` ← that capture); optional `needs`, on a chain or a step: what else a person has to settle, each line a review marker until it is removed |
| `roles` | the roles chains act as; a chain names one, and a step may name another for its own call; tokens are configured, never stored |
| `inputs` | values no step produced: synthetic placeholders shaped by the schema, `${unique}` for a per-run suffix; `needsReview` when only a person can say which object |
| `checks` | per step: `expectedStatuses` (empty until reviewed), `documentedStatuses` (for the reviewer), `invariants` (a response value equals a capture) |
| `mocks` | one WireMock stub per operation, answering what the document promises |
| `review` | per chain `ready`, `needs_review` (with what to fill in) or `blocked` (an emitter skips it) |
| `load` | what a load run offers: `mix` (chains and their weights), `plan` (a capacity staircase: `rates`, `stepHoldSeconds`, `rampSeconds`) and `serviceLevel` (`maxP95Millis`, `maxErrorRate`, `minDelivered`); optional, added within format version 1 |

What the builder infers from a document, and nothing more: a `POST` on a
collection whose created object carries an id becomes a chain — create, then
`GET` / `PUT` / `PATCH` on the item with the captured id, and its `DELETE` as
cleanup. Every other operation is a chain of its own. The load mix holds every
chain that only reads (`GET` / `HEAD`), one share each: writing under load is a
person's decision. The staircase (5, 10, 20, 40 iterations/s, 20 s a step, 5 s
ramps) and the service level (p95 ≤ 500 ms, errors ≤ 1 %, delivered ≥ 95 %)
are starting points to set for the system, never measured values.

### Who may do what: yours to write

A document lists calls, not rights, so the generator gives every step the chain's role and expects nothing. Two
questions about access are a person's to add to the model before the tests are emitted:

- **May somebody else do it?** Give the step a `role` of its own: the owner creates the order, the other role
  reads it and must get 403. A step without one acts as its chain, the cleanup's steps included.
- **Did a refused write change anything?** Remember the value before the write, and read it again after.

```json
"steps": [
  { "id": "orders.create", "operation": "orders.createOrder", "body": "…", "bindings": [],
    "captures": [{ "name": "id", "pointer": "/id" }, { "name": "before", "pointer": "/price" }] },
  { "id": "orders.change", "operation": "orders.updateOrder", "body": "…",
    "bindings": [{ "in": "path", "name": "id", "capture": "id" }], "captures": [] },
  { "id": "orders.after", "operation": "orders.readOrder",
    "bindings": [{ "in": "path", "name": "id", "capture": "id" }], "captures": [] },
  { "id": "orders.foreign", "operation": "orders.readOrder", "role": "other",
    "bindings": [{ "in": "path", "name": "id", "capture": "id" }], "captures": [] }
],
"checks": [
  { "step": "orders.change", "expectedStatuses": [403], "documentedStatuses": ["403"], "invariants": [] },
  { "step": "orders.after", "expectedStatuses": [200], "documentedStatuses": ["200"],
    "invariants": [{ "pointer": "/price", "equalsCapture": "before" }] }
]
```

**A 403 alone proves little.** It says what the server answered, not what it did. A chain built from the document
reads, then writes, and never looks again, so a server that answers 403 and changes the price anyway passes it. Only
the read after the write catches it, and that chain does not say it is missing: a document has no rights in it to ask
about. A draft from module-security does: it has the read, and a review marker for what that read must still show.

Each role's token comes from `TESTFORGE_ROLE_<ROLE>_TOKEN`. The scaffold that names them is written once: give a
project you already have a new role and add its line there yourself (`testforge-generated.properties` for Java,
`load-settings.yml` for k6; Python and TypeScript read the variable directly).

### Drafts from module-security

[`BusinessScenarioGenerator`](../docs/business-scenario-generation.md) turns a document and a few seeds — who owns
the object, who else tries what — into drafts. Name the file it wrote and each draft becomes a test in every target:

```yaml
forge:
  testgen:
    scenario-drafts:
      orders: build/security/scenario-drafts/business-scenario-drafts.json   # by spec id, from the same document
```

| In the draft | In the test model |
|---|---|
| draft `foreign-read` | chain `scenario.foreign-read`, a source of kind `scenario`; `ScenarioForeignReadTest`, `test_scenario_foreign_read.py`, `scenario-foreign-read.spec.ts` |
| `CONTROL`, `PROBE`, `VERIFY` steps, cleanup | steps in the same order, `scenario.foreign-read.probe`; cleanup |
| the role of each step | the step's `role`: here it comes from the seed a person wrote |
| captures and `${…}` names | captures, bindings and inputs, every input `needsReview` |
| empty statuses | empty `expectedStatuses`: neither the phase nor the kind of check says 403 |
| `needs` | a review marker each: at its call, or before the first call when it is about the whole test or its cleanup |

Nothing is sent until the markers before the first call and on its inputs are gone. The one to take most care with
stands at the read after the write:

```java
review("what GET /orders/{id} must still show after PATCH /orders/{id} as owner, compared with the read before it: …");
```

Answer it in the generated test, or in the model before the test is first written: a capture at the `owner-control`
step (`{"name": "before", "pointer": "/price"}`), an invariant in the check of `verify`, and the line removed from
the step's `needs`.

`report.md` (and `scenarios` in `--json`) lists every draft: the calls it makes, or why it is `blocked` and gives no
test, and what the model has no field for:

- the whole body the draft keeps as `before`: the model captures single fields;
- tenant aliases, fields that must be absent, isolation of a collection, typed business invariants: each is a review
  marker too, and is written in the generated test by hand;
- a request that sends a whole earlier response body, or any captured value as its body: such a draft is `blocked`.

The file is read strictly, as untrusted input: another format version, an id twice, an unknown field, a value where
`${…}` belongs, statuses or assertions somebody filled in, or an operation the document does not have refuse the
whole file, and nothing is generated for that spec. A suite a person reviewed is for `BusinessSecurityRunner`.

That runner also has a host allowlist and write switches; generated tests do not. They write to whatever
`TESTFORGE_BASE_URL` names, so point it at a test environment. They earn no security coverage either: that stays with
module-security.

No load mix gets these chains by itself, since they write. Added by a person, they run under k6 with its limit: a
foreign read breaks the step, a value that should not have changed is only reported.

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
RISKY load serviceLevel maxP95Millis: looser 500 -> 800: settings already written keep the old one, and a red run can turn green under the new one
```

A changed role is `RISKY`: tests already written pass as the old one. So is most of what changes in `load`. The load
script and its settings are written once, so a new plan never reaches them; they go on running, which is why nothing
there is `BREAKING` and `fail-on-breaking-changes` does not stop on it.

| In `load` | Impact | What happens to the script already written |
|---|---|---|
| a lower peak rate or a shorter hold, a looser level | `RISKY` | it keeps the old plan and level; take the new ones, and a run that was red can turn green with the system unchanged |
| a higher peak rate or a longer hold, a stricter level | `RISKY` | it passes what is no longer enough |
| other steps to the same peak, another ramp | `RISKY` | it runs the old ones, and the two results do not compare |
| a chain removed from the mix, its share, or the calls it makes | `RISKY` | it sends the old mix, so its sustained rate is of another load |
| a chain added to the mix | `SAFE` | it does not send it |
| the section added / removed | `SAFE` / `RISKY` | none was written / it runs with no plan to hold it to |

Weights are relative: 3 and 1 is the same mix as 6 and 2. A share is compared among the chains both mixes have.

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

## The load target

`new K6LoadEmitter(true, "k6").emit(model, dir)` writes the model's `load`
section as a k6 script in TypeScript and the settings that run it with
[module-load](../module-load/README.md#capacity-where-the-system-bends). k6
schedules the arrivals and measures; module-load passes the staircase, reads
each step and names the last one that held the service level. Nothing of
TestForge runs in k6.

```text
dir/
  load-settings.yml                    scaffold, once: forge.load with capacity (the plan and the service level), role tokens from the environment
  load.ts                              once: the team's from then on
  generated/                           replaced on every run: test-model.json, wiremock/mappings/*.json
```

`load.ts` is an open model (`ramping-arrival-rate`, scenario `capacity`):
each iteration runs one chain of the mix, picked by weight, with the steps,
captures, invariants and cleanup of its tests — the cleanup in a `finally`,
each of its steps only when what it sends was captured. Every sample carries
its step (`step:<rate>`, ramps `step:ramp`), and every step gets the no-op
thresholds that make k6 export its sub-metrics. Requests are named by their
call (`tags.name = "GET /products/{id}"`), never by URL, and a reviewed step
tells k6 which statuses are expected (`http.expectedStatuses`), so
`http_req_failed` counts what the reviewer said fails.

An unreviewed status or input is a review marker:

```typescript
review("expected status of GET /products/{id} (documented: 200, 404)");
```

and `setup()` throws `TESTFORGE-REVIEW …` before any request while one is
left: a draft never sends load. A person also sets the mix, the staircase and
the service level for the system before the first run.

The target's own check is `k6 inspect` with `forge.testgen.k6` (default `k6`)
and the model's staircase as `TESTFORGE_LOAD_STEP_RATES` /
`TESTFORGE_LOAD_STEP_HOLD_SECONDS`: the script must load — TypeScript, imports,
init code, options — and have the `capacity` scenario. It sends nothing. Without
a k6 the check says so instead of passing. A mix with nothing to run writes no
script and says why.

Run it in the profile that runs load, never the default one, and only against
an environment you own (`forge.load.script` is relative to the working
directory of the run):

```yaml
# application-load.yml
spring:
  config:
    import: file:load/load-settings.yml   # where the generated folder was copied
```

```java
@Autowired LoadRunner load;

@Test
void capacity() {
    LoadReport report = load.run();             // a staircase is meant to break: read it
    assertThat(report.capacity().sustainedRate()).isNotNull();
}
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
    targets: [java-junit]                # and/or python-pytest, typescript-playwright, k6-load
    python: python3                      # the Python target's check: a name on the PATH or a path
    node: node                           # the TypeScript target's check: a name on the PATH or a path
    k6: k6                               # the load target's check: a name on the PATH or a path
    base-package: com.example.tests.generated
    role: owner                          # optional; unset, chains act as the default role
    specs: []                            # empty = every spec above
    scenario-drafts: {}                  # <spec>: a business-scenario-drafts.json of module-security; none by default
    check: true                          # the target's own check after writing (javac; Python syntax, import, lint; tsc, playwright --list; k6 inspect)
    model-baseline-dir:                  # <spec>/test-model.json of the last accepted generation; unset = previous run
    fail-on-breaking-changes: false
```

Or as a command, with no Spring application around it — a person, a build step or the console's Generate view
runs it (`./gradlew :module-testgen:installDist`):

```bash
testforge-testgen --config testgen.yml [--set key=value]... [--json]
```

The YAML holds the same `forge.api-discovery.specs` and `forge.testgen.*`; a `--set` key without `forge.` is a
`forge.testgen.` key (`--set targets=python-pytest,k6-load`,
`--set scenario-drafts.orders=drafts/business-scenario-drafts.json`). It prints `report.md`, or the report as one JSON
line with `--json`, and exits 0 when every spec was generated and every check passed or could not run, 1 when a
spec or a check failed, 2 when there was nothing to generate or the configuration could not be read, 64 on a wrong
command line.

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

The runner reads documents and draft files only; it sends no request to any system. The
template engine is JMustache —
[docs/toolbox-decisions.md §4](../docs/toolbox-decisions.md#4-the-template-engine-of-the-test-emitters-187-e0).

## Limits of format version 1

- Bodies are JSON; a chain with another request content type is `blocked`.
- The Java target calls `ApiClient` directly, the Python target httpx and the TypeScript target
  Playwright's request context. Generated typed clients are not used: `module-api-codegen` is a later
  step, and the Python and TypeScript generators were measured and left out. A TypeScript team may add
  openapi-typescript for types — [why](../docs/toolbox-decisions.md#4-the-template-engine-of-the-test-emitters-187-e0).
- Bindings come from captures or inputs; values inside a body are not bound from earlier responses.
- The TypeScript target writes API tests only. A project's own browser tests are judged by `testforge run` through
  the HAR they record ([module-run](../module-run/README.md#browser-tests-runhar)).
- The load target writes k6 only; Locust, Gatling and Goose come on demand (E5, X1). Its script is not
  type-checked: k6 strips the types, and `k6 inspect` checks that it loads.
- Under load a wrong status counts against a step; a value that should not have changed is a k6 `check`, which is
  reported and fails no step. Ask that question in a functional test.

The examples:

- `TestGenerationExampleTest` generates the Java target from
  `write-chain-demo.yaml`, compiles, runs the draft in its own JVM against the
  generated mock (it fails on its review markers and still cleans up), then
  runs the reviewed chain green.
- `BusinessDraftReproductionExampleTest` reproduces the business-security example of module-security from a model:
  an order read by another role, and a refused price change read back. The reviewed tests pass the API that keeps
  its rules and fail on both counts against the one that does not. Java in the default build; Python, TypeScript
  and k6 with `TESTFORGE_PYTHON`, `TESTFORGE_NODE_MODULES` and `TESTFORGE_K6`.
- `ScenarioDraftTestsExampleTest` gets there from module-security's drafts: the two seeds of its example, the file
  the generator writes, the model, the tests. Unreviewed they fail on their markers and send nothing; reviewed they
  tell the same two APIs apart, in the same targets. Every kind of draft the generator writes is read.
- `PythonTestGenerationExampleTest` does with pytest what the first one does, in its own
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
- `K6LoadGenerationExampleTest` generates the load target from
  `write-chain-demo.yaml`: its only chain writes, so no script until a person
  adds it to the mix. With it added and a 2 → 4 iterations/s staircase, the
  draft is refused by `setup()` (module-load: `EXECUTION_ERROR`, no request
  reached the mock), and the reviewed script runs through module-load with the
  generated `load-settings.yml`: `PASSED`, both steps held, as many deletes as
  creates, module-quality's load dimension PASS. `LabShopK6FieldIT`, in the
  opt-in `labShopTest`, runs product reads and order placements (4 : 1) at 10,
  20 and 40 iterations/s against the lab shop. Both need a k6 2.3.0
  (`TESTFORGE_K6`, else `k6`); without it they are skipped and say so. Measured
  in December 2026: 960 requests, every step held (p95 128, 198 and 280 ms, no
  errors), peak 47.3 successful requests/s, load PASS 100 — the staircase ran
  out before the shop did.
