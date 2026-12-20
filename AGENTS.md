# TestForge — agent guide

## Checking another application

Start in the target application directory. If `./.testforge/forge` exists,
use it directly. For a fresh install use the pinned release on macOS or Linux
with curl and Python 3.9+. This keeps the runtime in the project.

```sh
curl -qfsSL --proto '=https' https://github.com/MickeyOrlov/TestForge/releases/download/installer-v1.3.0/install.py | python3 -I - --local
```

Read the installed skill and run `./.testforge/forge find "<task>" --starter`.
Preview a named scenario before writing custom code. For a running local API
with an OpenAPI document start with `./.testforge/forge scenario api-explorer get`.
Use `doctor <id>` to check prerequisites. Use `inspect` only for optional hints.
Use the [installation guide](tools/recipes/install.md) for updates or shared installs.

## Working on TestForge itself

Use `./forge install <application-directory>` to [connect an application](tools/recipes/install.md)
when requested. From its root use `./.testforge/forge` for all commands.
Start with [the consumer skill](skills/testforge/SKILL.md) and
`./forge find "<task>" --starter`. Review the goal and adapt the template.
Use `./forge scenario <id>` for named cases and `./forge init <id> ... --gate --out qa` for several checks.
Optionally use `./forge inspect <application-directory>` for stack hints.
Use `./forge ci --quick` for local workflow checks. Generate only the selected module and its
dependencies in a fresh directory. DEMO_PASSED only exercises a fixture.
The sections below cover maintaining or forking the template.

## Map

```
core/          ScenarioContext (typed thread-local), Waiter (polling, no sleeps)
module-contract/ JSON message contracts for API/queue/file drift checks
module-contract-monitor/ Kafka drift monitor: contract validation + shape diff report
module-api-discovery/ OpenAPI catalog + schema shape snapshots
module-api-codegen/ OpenAPI-first Java records + typed ApiClient skeletons
module-testgen/ test model (test-model.json + schema + diff) from OpenAPI and module-security's scenario drafts; targets java-junit, python-pytest, typescript-playwright, k6-load: review markers, a role per step, WireMock mock
module-run/    testforge run <job>: any language's tests through a recording WireMock proxy → http-summary, contract guard, api-coverage, passive security, JUnit XML
module-api-explorer/ runs an OpenAPI document against a live API; runtime contract report; contract guard for every ApiClient response; access matrix (operation × role); stub contract (WireMock stubs vs the downstream's document)
module-data/   RunUniqueValues, TemplateRenderer for generated test data
module-db/     DbWaiter, SqlLoggingDataSourcePostProcessor, SchemaValidator, DbState table diffs
module-db-contract/ schema snapshot, bounded diff, compatibility policy, CI gate
module-flow/   FlowRunner — deterministic state-machine paths with guardrails
module-state/  StateRecipe — reusable business state setup feeding @Prepared
module-faults/ Isolated Toxiproxy scopes over named, allowlisted dependencies
module-load/   Thin local k6 adapter: explicit runs, native thresholds, bounded process lifecycle and evidence
module-http/   ApiClient — REST Assured spec with scope/correlation/logging filters
module-security-audit/ internal three-layer aggregator: profile/plan, security-v1 reports and trusted process/CLI foundation; no scanner adapters
module-security/ opt-in passive/auth/ZAP/Nuclei/TLS checks, business security policies/coverage, pre-upload secret scan and value-free evidence
module-auth/   TokenProvider per role (static, OAuth2, local JWT, API key, session cookie), @AsUser, auth filter
module-kafka/  KafkaProbe — topic buffer/search; composes with module-contract
module-rabbitmq/ RabbitProbe — exchange buffer/search on a queue of its own; publisher with confirms
module-gherkin/ optional Cucumber steps over the modules: scope per scenario, ${vars}, HTTP steps
module-mock/   ScopedMockClient/MockScope — per-scenario stubs on shared WireMock
module-reporting/ run-scoped artifact index (manifest/summary), resource monitor, optional Allure attachments
module-quality/ judges a finished run: dimensions with formulas, quality.md/json, gate
module-mail/   Mailpit recipient scopes, bounded capture API and isolated cleanup
module-a11y/   axe-core checks, explicit adoption baseline and sanitized accessibility evidence
module-web/    PrewarmRunner — warm key pages once per suite
module-web-playwright/ Playwright lifecycle + Page fixture + failure artifacts
module-mobile-appium/  Appium lifecycle, device matrix, failure artifacts
module-api-fuzz/ delegating schema-aware fuzzing to Schemathesis
example-tests/ reference suite, runs offline (embedded WireMock + H2)
architecture-tests/ ArchUnit guardrails: module boundaries, conventions below as executable rules (never published)
```

All modules are Spring Boot auto-configurations (see
`src/main/resources/META-INF/spring/...AutoConfiguration.imports` in each).
Config lives under the `forge.*` prefix; properties classes are records named
`*Properties`. One Spring profile per test environment
(`application-<environment>.yml`).

## Toolbox rule (read before writing any new capability)

TestForge is a toolbox of proven open-source tools with TestForge handles, not
a set of home-made ones — see "A toolbox, not a home-made hammer" in the
README and the inventory in [docs/toolbox.md](docs/toolbox.md).

- **Search first.** Before implementing a capability, find the established tool
  for it (docs/toolbox.md, then the ecosystem). If one exists, the module is an
  adapter: configuration, safety policy, process or library wiring, evidence
  in the run index. It never re-implements the tool.
- **Own code needs a written reason.** Build it only when no tool does the job
  or none fits the constraints (offline, no server, license); record why, as
  [docs/api-fuzz-prototype-analysis.md](docs/api-fuzz-prototype-analysis.md)
  did when the home-made fuzzer gave way to Schemathesis.
- **Rare tools stay out of the way.** Opt-in, excluded from `./gradlew build`'s
  traffic, no dependency forced on modules that do not use them, NOT MEASURED
  when absent.
- **Keep the inventory true.** A change that adds, replaces or removes a tool
  updates its row in docs/toolbox.md in the same commit.

## Build & verify

```bash
./gradlew build                  # full check: compile + example suite
./gradlew :example-tests:test    # just the reference tests
./gradlew :architecture-tests:test  # module boundaries and conventions
```

Definition of done for any change: `./gradlew build` is green. The example
suite is the living documentation — when you change a module's behaviour,
update its example test in the same commit.

Production modules can also be consumed as Maven libraries. Run
`./gradlew publishTestForgeLibraries` and then
`./gradlew -p smoke-tests/library-consumer test` to verify the published JAR,
POM, transitive dependencies, and Spring Boot auto-configuration from an
independent build. `example-tests` is living integration documentation inside
the TestForge source tree; `smoke-tests/library-consumer` validates external
Maven consumption without project dependencies. They are complementary and
must not replace each other. `example-tests` is never published.

## Adaptation playbook (new project)

1. **Rename**: group `io.testforge` and packages → target namespace;
   `rootProject.name` in settings.gradle.
2. **Environments**: create `application-<environment>.yml` per environment in the test
   module's resources. Never commit secrets — reference env vars or a secret
   manager.
3. **module-mock**: find the field that ties a downstream request to one test
   scenario (for example, a test scope, correlation id, or request id that the
   system under test echoes into mock-bound calls). Point
   `forge.mock.scope-json-path` at it. This is THE critical adaptation step — without a correct scope field,
   parallel tests will fight over shared stubs.
4. **module-http**: set `forge.http.base-url` per environment profile (plus
   `services.<id>` when tests span several backends) and inject `ApiClient`
   instead of building specifications in test code. Leave
   `forge.http.scope.json-path` unset — it follows `forge.mock.scope-json-path`
   so the correlation field is configured once. Extend
   `forge.http.logging.redact-*` with the product's own credential field names
   BEFORE the first CI run uploads a log. Authentication goes in as an
   `ApiRequestCustomizer` (per specification) or a REST Assured `Filter` bean
   (per request); any `Filter` bean in the context is applied to every request.
   Turn `retry.enabled` on only where infrastructure noise is real. For
   role-based tokens use **module-auth** instead of a hand-written customizer:
   one `forge.auth.roles.<role>` entry per test persona (secrets from env
   vars), `@AsUser("<role>")` on tests; `local-jwt` when the system under test
   accepts a shared signing secret, so CI needs no identity provider.
   Once roles exist, declare who may call what in `forge.access-matrix`
   (module-api-explorer) and run `AccessMatrixRunner.assertHealthy()` from an
   environment job: it calls every read operation as every role and fails on
   a role that gets in where it should not.
5. **module-db**: add JPA entities + Spring Data repositories for the service
   tables tests need to assert on (separate Gradle module per service DB if
   there are many). Write one `SchemaValidator` test per entity and schedule
   them in CI — they catch service migrations that silently break mappings.
   If the product publishes client/DTO artifacts (a rest-client module,
   generated OpenAPI models), DEPEND on them instead of duplicating classes:
   the compiler then catches DTO drift, `SchemaValidator` catches DB drift,
   module-contract catches runtime payload drift — three independent layers.
   Enable `forge.db.repository-polling.enabled` only when you want `waitBy...`
   default repository methods to poll matching `findBy...` queries.
6. **module-db-contract**: capture the schema of the database tests depend on
   with `dbContractRunner.writeBaseline()`, commit or archive that snapshot, and
   run `assertCompatible()` from a scheduled or review job — never the default
   build, which has no database to inspect. Set `forge.db-contract.schema` and
   exclude migration bookkeeping tables (`flyway_schema_history`,
   `databasechangelog`) through `exclude-tables`. That job must also set
   `forge.db-contract.enabled=true`: `assertCompatible()` fails closed while the
   check is disabled rather than passing without inspecting anything, so a job
   that forgets it is told, not silently green. `run()` is the reporting-only
   entry point and stays usable either way. Leave `fail-on.risky` and
   `fail-on.unknown` at `false` until the first reports have been read; turn
   `risky` on once the team trusts the baseline. Promoting a new baseline is
   always an explicit `writeBaseline()` call in a reviewed change, never a side
   effect of the check. Projects with their own rules replace the
   `DbCompatibilityPolicy` bean instead of editing the module.
7. **module-contract**: encode external API/event/file payloads as
   `MessageContract`s and validate them in scheduled checks. This is the
   neutral core for Kafka/topic drift monitoring: the consumer adapter pulls
   payloads, this module decides whether the shape changed.
8. **module-contract-monitor**: for scheduled Kafka drift checks, register
   `ContractMonitorCase` beans and run `ContractMonitorRunner.assertHealthy()`
   from a JUnit job. Enable Kafka topics only in the environment profile that
   has broker access. Keep baseline artifacts as CI artifacts or explicit
   inputs; do not auto-rewrite `src/test/resources`. Shape snapshots must
   contain types only, never real payload values.
9. **module-api-discovery**: point `forge.api-discovery.specs.<id>.location`
   at local OpenAPI files in the default build and run
   `ApiDiscoveryRunner.assertHealthy()` from a scheduled or review job. URL
   specs belong only in explicit environment profiles. Store catalog/shape
   baselines as CI artifacts or checked project inputs; snapshots contain
   schema shape only, never example values.
10. **module-api-codegen**: reuse the `forge.api-discovery.specs` registry and
   run `ApiCodegenRunner.assertGenerated()` only when generated API sources
   are requested. Keep the default output under `build/generated/testforge`;
   never point generation at a hand-maintained source directory. Generated
   records and clients are transport scaffolding, not business tests. V1 does
   not attach its output to a Gradle source set automatically. In CI, point
   `forge.api-codegen.surface-baseline-dir` at the last accepted
   `<spec>/surface.json` so the report says which tests a new document breaks.
10a. **module-testgen**: reuse `forge.api-discovery.specs`, choose `forge.testgen.targets` (`java-junit` by
   default, `python-pytest`, `typescript-playwright`, `k6-load`), set `forge.testgen.role` (and `base-package`
   for Java), and call `TestgenRunner.assertGenerated()` or `testforge-testgen` only when drafts are wanted.
   Generated tests fail on their review markers until a person fills in the expected statuses and identifiers;
   they are the team's from then on and never overwritten. Who may do what is that person's too: a step of the
   model may name its own `role`, and a refused write needs a read after it. To start from drafts that already
   carry both, name the file of module-security's `BusinessScenarioGenerator` in
   `forge.testgen.scenario-drafts.<spec>`. Run the tests with `TESTFORGE_BASE_URL` (the system, or WireMock over
   `generated/wiremock`) and `TESTFORGE_ROLE_<ROLE>_TOKEN`; the load script runs through module-load with its
   `load-settings.yml`. Point `forge.testgen.model-baseline-dir` at the last accepted
   `<spec>/test-model.json` to read what a new document, role or load plan changes for tests.
10b. **module-run**: for tests that are not Java (pytest, Playwright, Jest), declare the job in
   `testforge.yml` with `run.upstream` (one of its `targets`), `run.junit` and `run.settings` (the same
   `forge.api-discovery`, `forge.contract-guard` and `forge.security.passive` keys a Java suite sets), make
   the tests read `TESTFORGE_BASE_URL`, and run `testforge run <job>`. Judge the run with the
   `testforge-quality check` line it prints. Never add a TestForge library to the target language.
   When a browser page calls the API by its own address, record a HAR per test (Playwright `recordHar`, bodies
   embedded) and name its directory in `run.har`. A HAR holds cookies, tokens and bodies: never upload it.
11. **module-api-explorer**: reuse the same `forge.api-discovery.specs`
   registry and set `forge.http.base-url` for the environment. Leave
   `forge.api-explorer.methods` at its default — GET/HEAD/OPTIONS need no
   opt-in, and anything else needs BOTH the method listed and
   `allow-unsafe-methods=true`. Never enable write methods against a shared
   environment. Run `ApiExplorerRunner.assertHealthy()` from an environment
   profile job, never the default build; `fail-on.contract-mismatch` stays
   false until the first report has been reviewed. Feed missing identifiers
   through `forge.api-explorer.parameters` — the report prints the block to
   paste. Redaction follows `forge.http.logging.redact-*`; extend it before the
   first run uploads artifacts.
12. **module-api-fuzz**: reuse `forge.api-discovery.specs`, leave methods at the default, never enable write methods against a shared environment, install Schemathesis separately, run it from an environment profile job and never the default build. Read the first `report.md`, copy what the team accepts into `forge.api-fuzz.accepted-findings`, then turn `fail-on-findings` on: it fails on new findings only.
12b. **module-faults**: use a fresh `faults.on(name)` scope per scenario, point the tested dependency at its endpoint before opening connections, and close the scope. Upstreams require an exact allowlist; Docker/control traffic starts only on explicit calls.
12a. **module-load**: install the pinned k6 binary separately, enable `forge.load.enabled` only in a load profile, set a trusted local script and explicit `base-url`, then call `LoadRunner.assertHealthy()` from a dedicated job. Scripts use native k6 options/thresholds and the documented `handleSummary` hook. For where the system bends, enable `forge.load.capacity` with `docs/examples/load-capacity.js`: a per-step table, the sustained rate (last step that held the service level) and an optional `required-rate` gate in `report.md`. No load runs in the default build; `:module-load:k6Test` verifies the adapter against an owned loopback server. Optional `forge.load.prometheus.*` feeds the provisioned `infra/load` stack; `:example-tests:loadTest` requires an explicit target, and `:module-load:observabilityTest` verifies the full metrics path. For optional API research → load orchestration, use `:example-tests:apiLoadTest` and `tools/api-load/README.md`: inputs and producer reports are files; the upstream generator prepares a native client; module-load still depends only on core.
12c. **module-mail**: point the product SMTP client at a test-only Mailpit instance before startup, enable `forge.mail`, pass each fresh scope recipient into the product, assert captured content and close after senders stop. Never enable forwarding; configure server retention. Run `:example-tests:mailTest` explicitly.
13. **module-data**: use `RunUniqueValues` around domain generators and
   `TemplateRenderer` for payloads or tables that reference scenario values.
   For expensive domain states implement `PreparedDataProvider<T>` (drive the
   product API, typically a module-flow run inside `prepare(tags)`), then
   inject objects into tests with `@Prepared` + `PreparedParameterResolver`.
   Stock hot variants with `pool.preload(...)` in a suite hook; wire refill
   or metrics through `PoolEventListener`. Declare the product's objects as
   `Factory` instances, put `f.tagged()` into a field the product stores
   (name, email, reference) and set `forge.data.isolation.run-tag` to the CI
   run id, so tests on a shared environment filter with `DataIsolation::owns`
   and `Factory.create(...)` removes what they made.
14. **module-flow**: use `FlowRunner` for long setup paths where a scenario must
   reach a deep state through deterministic transitions. Keep steps small and
   idempotent; the runner should make failures readable by showing the path.
15. **module-state**: for reusable business setup, implement
   `StateRecipe<T, S>` and expose it through `StatePreparedDataProvider`. Tests
   then ask for `@Prepared(tags = "approved")` or
   `@Prepared(tags = {"state:approved", "tenant:demo"})` instead of repeating
   setup calls. Recipes should use product/test-support APIs and `FlowRunner`;
   direct DB writes are an explicit project decision, not the default.
16. **module-kafka**: enable `forge.kafka.enabled` only in profiles that have
   broker access. Use `KafkaProbe` to find messages by topic/key/header/JSON
   path; shape checks compose with `module-contract` (await the message, then
   `assertValid` its value) — never reintroduce a hard dependency between the
   two modules. On RabbitMQ, **module-rabbitmq** does the same: list the
   exchanges in `forge.rabbitmq.bindings` (routing key `#` on a topic
   exchange), enable `forge.rabbitmq.enabled` only where the broker is
   reachable; its queue is its own, so it never takes a service's messages.
   Delete whichever broker module the product does not use.
17. **module-reporting**: enable `forge.reporting.artifacts.enabled=true` in
   CI profiles to collect run diagnostics into a unified directory
   (`build/testforge-artifacts/<run-id>/`) with a `manifest.json` and `summary.md`
   index. Producing modules publish through the `ArtifactSink` seam in `core`.
   Turn `forge.reporting.resource-monitor.enabled=true` on for JVM memory/CPU
   sampling.
17a. **module-quality**: add a CI step after the test jobs that runs one
   JUnit test calling `qualityRunner.assertAcceptable()` with
   `forge.quality.enabled=true`, pointed at those jobs' `build/test-results`
   and run index — copy `example-tests`' `qualityGate` task and
   `QualityGateTest`. Read the first `quality.md` before tightening
   `max-flaky-rate` or `fail-on`. Keep `forge.quality.history.dir` in the CI
   cache between runs (and the commit in `GITHUB_SHA` / `CI_COMMIT_SHA` /
   `GIT_COMMIT` or `history.revision`): flakiness on unchanged code and
   durations against their own median need the last runs, not one.
   [docs/examples/quality-gate.github-actions.yml](docs/examples/quality-gate.github-actions.yml)
   is the whole job for GitHub Actions: history cache, run index, gate,
   artifacts and the summary on the pull request.
17b. **module-a11y**: enable only for explicit UI checks on an existing Page; use reviewed page templates, inspect native findings and promote baselines explicitly. Manual-review results never pass; browser examples stay out of the default build.
18. **module-web**: list the 2–4 heaviest pages of the system under test in
   `forge.prewarm.urls` for the CI profile. Read `prewarm.md` after the first
   run: a page "ended at" a sign-in URL warmed the login wall, not the page.
   `fail-when-unreachable=true` stops a CI run at startup when the environment
   is down.
19. **module-mobile-appium**: put real devices in explicit mobile profiles,
   never in the default build. `forge.mobile.appium.enabled=true` only creates
   beans; sessions open lazily when a test requests `AppiumSession` or
   `AppiumDriver`. Use `devices.<id>` + `@MobileDevice("id")` for matrix
   selection, keep local node startup opt-in with `node.auto-start=true`, and
   upload `build/appium-artifacts` from mobile CI jobs — it holds the failure
   artifacts and the local node's `appium-node.log`. Screen objects and
   provider-specific clients stay in the adapted project.
20. **module-gherkin** (optional): only for a team that writes feature files.
   One `@Suite` class lists `io.testforge.gherkin.glue`, one step package per
   module it uses (`io.testforge.gherkin.http`, …) and the project's own
   steps; exactly one glue class carries `@CucumberContextConfiguration`.
   Domain steps ("a paid order") are the project's, on module-state/flow.
   Otherwise delete the module.
21. **Select modules.** Prefer a standalone consumer. In a source fork, prune
   dependent examples, build references, recipe cards and architecture rules
   together with each removed module. Verify the remaining build.
22. **Client/DTO artifacts (drift layer 3).** When the product publishes a
   versioned client or DTO module (OpenAPI-generated stubs, shared event
   types), make the test module depend on it instead of duplicating JSON
   shapes in test code. Keep `SchemaValidator` (DB mappings) and
   `module-contract` (payload shape on the wire) as complementary checks —
   not replacements for a shared artifact when one exists.

Future modules and staged work live in [docs/ROADMAP.md](docs/ROADMAP.md).

## Conventions

- Java 21 LTS toolchain (auto-provisioned via foojay resolver), Spring Boot 3.5.x,
  Gradle 9.x. No Lombok in template code (adapters may add it).
- When ordering against optional Spring Boot auto-configurations from a module
  that does not depend on that technology, use the string-based `afterName`
  attribute, not a class reference.
- No `Thread.sleep` anywhere — use `Waiter`/`DbWaiter`. If you believe you
  need a sleep, you need a polling condition you have not written yet.
- Test data must be unique per run (UUID/timestamp suffixes), never shared
  fixtures mutated in place.
- Every new module ships: auto-configuration + `*Properties` record +
  README.md + at least one example test in example-tests.
- Mock stubs: defaults are low priority (10+), scoped stubs are priority 1
  and ALWAYS carry the scope matcher. Never register an unscoped catch-all
  from inside a test.

## Architecture guardrails

`architecture-tests` turns the conventions above into failing tests, so they hold
for agents and humans alike. A red guardrail means the change broke a rule, not
that the rule is stale. What is enforced:

- `core` depends on no other module; modules depend only on the neighbours listed
  in `Modules.ALLOWED_DEPENDENCIES` (a new edge is a deliberate edit there).
- No `Thread.sleep`/`TimeUnit.sleep`, no Lombok, no `System.out`/`System.err`, no
  `java.util.logging`, no field injection in production code.
- No `ArtifactSink.directoryFor` outside `core` and `module-reporting`: run files
  come from `ArtifactSink.newFile` (see Known sharp edges).
- Every module has exactly the shape a new module must ship: a
  `TestForge*AutoConfiguration` listed in its `AutoConfiguration.imports`, `*Properties`
  records bound under `forge.*`, a README, and an example or own test.

Adding a module also means registering it in `Modules.ROOT_PACKAGES`
(`architecture-tests/src/test/java/io/testforge/architecture/Modules.java`).

## Per-module guides and playbooks

Before changing a module, read its own `AGENTS.md` (for example
[module-db-contract/AGENTS.md](module-db-contract/AGENTS.md)): scope, allowed
dependencies, invariants that must not break, and where its tests live. This
file stays the map and the adaptation playbook; module files are about changing
the module itself. Every module must have one (enforced by `architecture-tests`).

Recurring kinds of work have step-by-step playbooks in
[docs/agents/](docs/agents/README.md): adding a module, changing a module,
reviewing a module. Adapting a fresh clone follows
[docs/adaptation-checklist.md](docs/adaptation-checklist.md).

## Known sharp edges

- `SchemaValidator` resolves names reflectively: `@Column`/`@JoinColumn`/
  `@Embedded` with `@AttributeOverride`, mapped superclasses and the three
  inheritance strategies. Implicit names follow `forge.db.schema-naming`
  (`snake-case` by default, `as-is`, or a `SchemaNamingStrategy` bean) — set it
  to the service's ORM naming, or "missing column" findings are noise.
  `@SecondaryTable` and `@AssociationOverride` are not resolved. Index and
  foreign-key drift only covers what the mapping declares (`@Column(unique)`,
  `@Table(indexes)`, `@ForeignKey`); `forge.db.schema-foreign-keys: all`
  expects a key behind every join column.
- `module-db-contract` matches tables, columns, indexes and foreign keys by
  name, so a rename reads as a removal plus an addition. It stores identifiers
  exactly as the vendor reports them (PostgreSQL lower, H2 upper), which makes
  snapshots comparable within one database lineage but not across vendors. It
  stays on generic JDBC retrieval on purpose: letting SchemaCrawler match a
  known server type makes it demand that vendor's plugin on the classpath.
- `SqlLoggingDataSourcePostProcessor` wraps the DataSource bean, so beans
  expecting the concrete type (e.g. `HikariDataSource`) will break under it.
  Configure the pool through `spring.datasource.*` properties instead of
  casting the bean.
- Prewarm downloads a Chromium on first run (`playwright install chromium`
  in CI images avoids the per-run download).
- `module-api-explorer` sends real traffic. It is inert unless
  `forge.api-explorer.enabled=true`, and write methods need two keys, not one.
  Ant `exclude-paths` of the form `/tasks/**` also match `/tasks` itself.
  Write chains send request bodies only from `forge.api-explorer.bodies`
  templates and run `DELETE` last; the report header states how many write
  requests reached which environment.
- - `module-http` scope injection rewrites JSON bodies sent as a string or byte
  array. REST Assured serializes object/POJO bodies *after* filters run, so
  those requests need `forge.http.scope.header` instead of the JSON path —
  and the mock must then match on that header (`forge.mock.scope-header`,
  which `module-http` also follows by default). The same applies to GET and
  DELETE, which have no body to carry the scope.
- Test servers bind loopback explicitly: `WireMockConfiguration.options()
  .dynamicPort().bindAddress("127.0.0.1")`, `HttpServer.create(new
  InetSocketAddress("127.0.0.1", 0), 0)`. A bare `dynamicPort()` listens on the
  dual-stack wildcard, and on macOS/BSD any other process that later binds
  `127.0.0.1` on that same port with `SO_REUSEADDR` (IDE helpers, another
  build's servers) wins every `localhost` connection. The whole test class then
  fails at once with `Connection reset` / `header parser received no bytes`,
  and the next run is green. With the loopback bind, the other process's bind fails instead.
- A `RequestSpecification` built by `RequestSpecBuilder` cannot be sent on its
  own (no response specification attached); `ApiClient` merges it into
  `RestAssured.given()`.
- `module-contract` is payload *shape* validation, not consumer-driven
  contract testing. Its rule DSL is deliberately minimal: when you need
  patterns, enums or ranges, swap the internals for JSON Schema
  (`com.networknt:json-schema-validator`) behind the same `MessageContract`
  API — do not grow the homemade DSL.
- `module-api-codegen` maps `oneOf`/`anyOf` to `Object` and enum schemas to
  their wire scalar type in v1. Generated sources are a build artifact: the
  runner compiles them into `<spec>/classes` to prove they build
  (`forge.api-codegen.compile`), but does not put them on any source set.
- `module-api-fuzz`: `--include-method` alone does not stop the coverage phase from emitting unspecified methods. TestForge also generates a config file to enforce the safety policy.
- Every Spring context of a test JVM writes into the same run directory. A
  producer that writes a run-wide summary when its context closes takes the
  file from `ArtifactSink.newFile(source, name)` (`name`, `name-2`, …), never
  `directoryFor(source).resolve(name)`: under a fixed name the context that
  closes last overwrites the others, and module-quality judges a fraction of
  the run. Readers merge the files registered under that name.
- Artifact reporting (`forge.reporting.artifacts.enabled`) and resource usage monitoring (`forge.reporting.resource-monitor.enabled`) are disabled by default (`false`); set `forge.reporting.artifacts.enabled=true` in CI profiles to generate run manifests and summaries. When `module-reporting` is absent or disabled, `ArtifactSink.NO_OP` is active, so producer calls succeed silently without collecting artifacts into a run directory.

Security adoption: enable `forge.security.passive.enabled`, then call
`SecurityRunner.assertAcceptable()` after API tests and before artifact upload.
Read module-security/README.md for applicability and coverage limits.

Security audit adoption: add module-security-audit for private system profiles and
explicit plan generation. Enable forge.security-audit.enabled, parse a JSON profile
with SecurityAuditProfiles, then call SecurityAuditPlanner.plan. Plans are not
measured security evidence. For a real application-layer scan register `ZapAuditAdapter`
(module-security on the classpath, pinned ZAP image pulled, an alias per operation) and run the
executor; `SecurityAuditZapIT` is the acceptance. For service repositories and images register
`TrivyAuditAdapter` (pinned Trivy pulled, a database directory filled beforehand); `SecurityAuditTrivyIT`
(`:example-tests:trivyTest`) is the acceptance. For HTTPS endpoints register `TestsslAuditAdapter`
(module-security on the classpath, pinned testssl.sh pulled); `SecurityAuditTestsslIT`
(`:example-tests:securityTlsTest`) is the acceptance. For TCP ports on literal IP addresses register
`NmapAuditAdapter` (native Nmap 7.993 installed separately, declared exposed ports); `SecurityAuditNmapIT`
(`:example-tests:nmapTest`) is the acceptance. For header checks on service pages register
`NucleiAuditAdapter` (module-security on the classpath, pinned Nuclei image pulled); `SecurityAuditNucleiIT`
(`:example-tests:securityNucleiTest`) is the acceptance. For fuzzing read-only API operations register
`SchemathesisAuditAdapter` (module-api-fuzz on the classpath, Schemathesis 4.24.3 installed separately);
`SecurityAuditSchemathesisIT` (`:example-tests:schemathesisAuditTest`) is the acceptance. Ordered implementation: docs/security-audit-roadmap.md.

Front-end budgets: use the explicit `:example-tests:lighthouseTest` workflow in `tools/lighthouse/README.md`. Native Lighthouse CI owns assertions and reports; no browser or node tooling runs during the default build.

OpenAPI security lint: run `:example-tests:spectralLint -PspectralSpecs=...` (`tools/spectral/README.md`) and point `forge.quality.sarif.reports` at `build/spectral`. Native Spectral with the pinned OWASP API Top 10 ruleset owns the rules; local documents only, no remote `$ref`, never in the default build.

Dependency vulnerabilities: `./gradlew osvScan` builds the CycloneDX SBOM of the published modules (`cyclonedxBom`) and scans it with the pinned OSV-Scanner image into `build/sarif/osv-scanner.sarif` for the quality gate. It needs network access to OSV.dev and never runs in the default build.

Dependency licenses: `./gradlew licenseScan` reads the same SBOM's licenses with the pinned Trivy image, offline, into `build/sarif/trivy-licenses.sarif`; each package counts under its mildest listed license (a POM's list is a choice). A team's policy goes in a `trivy.yaml` passed as `-PlicenseConfig`. Never in the default build.
