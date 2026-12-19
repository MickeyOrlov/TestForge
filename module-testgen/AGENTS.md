# module-testgen: working on this module

Read the root [AGENTS.md](../AGENTS.md) first. This file is about *changing*
`module-testgen`; how to *use* it lives in [README.md](README.md).

**Scope:** the test model (`test-model.json`, its schema and diff), building it from OpenAPI, adding the drafts
module-security wrote from the same document (`ScenarioDrafts`), and emitters that render tests from it: `java-junit`, `python-pytest`, `typescript-playwright` and `k6-load`. Spec: issue #187,
part 2 (M1, E0–E4).

**May depend on:** `module-api-discovery` (parsed documents, the spec registry, `ApiChange`). Nothing else:
the Java target's tests use `module-http` and `module-auth` as generated text; this module only compiles
against them in its own tests.

## Invariants (do not break)

- **Generated is not verified.** `expectedStatuses` stay empty until a person fills them in, and every
  unreviewed check or identifier becomes a `review(...)` marker that fails with `TESTFORGE-REVIEW`.
  Never derive an expectation from the document alone.
- **Rights are a person's.** The builder never sets a step's `role` (a draft's roles come from its seed), adds a read after a write or guesses that a
  call should be refused. Emitters ask `Chain.roleOf(step)`, never `chain.role()`, for who a call acts as — the
  cleanup too — and take every token from `TESTFORGE_ROLE_<ROLE>_TOKEN`. `TestModel.roles(…)` is who needs one.
- **The model is language-neutral and value-free.** No observed values, no examples or descriptions from
  the document, no credentials; inputs are synthetic and carry `${unique}`. Anything an emitter needs is in
  the model and in `test-model.schema.json` — never in Java-only fields.
- **The schema and the records move together.** A field added to `TestModel` is added to the schema in the
  same change; removing a field or changing its meaning bumps `FORMAT_VERSION`. `OpenApiTestModelBuilderTest`
  validates the reference documents' models against the schema.
- **Templates are layout only** ([docs/toolbox-decisions.md §4](../docs/toolbox-decisions.md)): no
  JMustache helpers or lambdas. Names, escaping and marker text are decided in `JavaJunitEmitter` and
  `JavaText`.
- **Document text reaches code only through `JavaText.literal` or `JavaText.javadoc`**, and identifiers only
  through `JavaText.type` / `member`. `JavaJunitEmitterTest.documentTextNeverBecomesCode` holds the hostile
  cases; a new template construct gets one.
- **The team's files are the team's.** Scaffold and tests are written once and never overwritten;
  only `generated/` is replaced. The target's check (`javac`) runs over kept files too.
- **A generated test cleans up whatever it created**, captures before any check can stop it, and a
  failing cleanup never hides the step's failure.
- **A scenario draft is untrusted, and the file is the only tie to module-security.** `ScenarioDrafts` reads
  `business-scenario-drafts.json` strictly, checks every name by a pattern, refuses a file whole and never quotes its
  text. No dependency on module-security, not even for tests: `ScenarioDraftTestsExampleTest` in example-tests runs
  the real generator, so a change of its format shows there.
- **What a draft owes is never lost.** Each of its `needs` is an unreviewed status, an input to review or a line of
  `Chain.needs` / `Step.needs`, which every target renders as a review marker; what the model cannot hold is in
  `Outcome.notes`. Markers about the whole test come before the first call, so a draft creates nothing it may not
  remove.
- **A changed `load` is `RISKY`, never `BREAKING`, and never silent.** The load script and its settings are written
  once, so they go on with the old mix, plan and level. `TestModelDiff` says so for a looser level and a lighter plan
  too: either can turn a red run green. A field added to `TestModel.Load` is compared there in the same change.
- The runner reads documents and draft files only and never sends a request.

## Tests

Own: `OpenApiTestModelBuilderTest`, `TestModelDiffTest`, one `*EmitterTest` for each target, `StepRolesTest` (one
call as another role, in the model, the diff and all four targets), `ScenarioDraftsTest` (what a draft becomes, every refusal),
`TestgenRunnerTest`, `TestgenCliTest`.
Examples: `TestGenerationExampleTest` (generates, compiles, runs the draft and the reviewed test in their own
JVM against the generated WireMock mock), its Python, TypeScript and k6 counterparts, and
`BusinessDraftReproductionExampleTest` (E1's last criterion, against an API that keeps its rules and one that does
not), and `ScenarioDraftTestsExampleTest` (the same two cases from module-security's drafts). Published JAR: `PublishedTestgenSmokeTest` in smoke-tests/library-consumer.
`TESTFORGE_PYTHON`, `TESTFORGE_NODE_MODULES` and `TESTFORGE_K6` switch on what needs another toolchain; without
them those tests are skipped, so run them after touching that target.

## Before you finish

- `./gradlew :module-testgen:test :architecture-tests:test` is green, then `./gradlew build`.
- Public behaviour changed → update [README.md](README.md) and the example test in the same commit.
- A new target goes under `src/main/resources/io/testforge/testgen/emitters/<target>/` with its own
  check, and its row in docs/toolbox.md.
