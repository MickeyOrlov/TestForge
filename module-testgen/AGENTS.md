# module-testgen: working on this module

Read the root [AGENTS.md](../AGENTS.md) first. This file is about *changing*
`module-testgen`; how to *use* it lives in [README.md](README.md).

**Scope:** the test model (`test-model.json`, its schema and diff), building it from OpenAPI, and emitters
that render tests from it — today the Java target (`java-junit`). Spec: issue #187, part 2 (M1, E0, E1).

**May depend on:** `module-api-discovery` (parsed documents, the spec registry, `ApiChange`). Nothing else:
the Java target's tests use `module-http` and `module-auth` as generated text; this module only compiles
against them in its own tests.

## Invariants (do not break)

- **Generated is not verified.** `expectedStatuses` stay empty until a person fills them in, and every
  unreviewed check or identifier becomes a `review(...)` marker that fails with `TESTFORGE-REVIEW`.
  Never derive an expectation from the document alone.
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
- The runner reads documents only and never sends a request.

## Tests

Own: `OpenApiTestModelBuilderTest`, `TestModelDiffTest`, `JavaJunitEmitterTest`, `TestgenRunnerTest`.
Example: `TestGenerationExampleTest` (generates, compiles, runs the draft and the reviewed test in their own
JVM against the generated WireMock mock).

## Before you finish

- `./gradlew :module-testgen:test :architecture-tests:test` is green, then `./gradlew build`.
- Public behaviour changed → update [README.md](README.md) and the example test in the same commit.
- A new target goes under `src/main/resources/io/testforge/testgen/emitters/<target>/` with its own
  check, and its row in docs/toolbox.md.
