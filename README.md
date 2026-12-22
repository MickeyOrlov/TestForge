# TestForge

![License](https://img.shields.io/badge/license-Apache--2.0-blue)
![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F)
[![CI](https://github.com/MickeyOrlov/TestForge/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/MickeyOrlov/TestForge/actions/workflows/build.yml)

**Run ready-made QA checks in an existing application, in any language.**

From the **application root** on macOS or Linux with curl and Python 3.9+,
install the pinned release locally. No clone, pip install or admin access required.
Review the [installer](tools/recipes/install.md) before running it.

```sh
curl -qfsSL --proto '=https' https://github.com/MickeyOrlov/TestForge/releases/download/installer-v1.3.0/install.py | python3 -I - --local
```

Append `--update` for an existing local install. Start with a task, then preview
a scenario before writing tests. For example, with a local OpenAPI service:

```sh
./.testforge/forge find "check all GET endpoints in OpenAPI" --starter
./.testforge/forge scenario api-explorer get
./.testforge/forge doctor api-explorer --live
```

Review the [inputs and run command](tools/recipes/scenarios.md#check-a-running-local-api).
JUnit checks use JDK 21 and Gradle dependencies. The CLI installs project
skills for Codex, Claude Code and Cursor. Stack inspection is optional.

For JVM teams adopting the framework, TestForge also provides a Java 21,
Spring Boot 3.5.x and Gradle 9.x template and individual Maven libraries.

### Why TestForge?

1. **Opinionated, not magical**: TestForge arranges proven tools into a
   maintainable test architecture; it does not replace Spring, JUnit,
   Playwright, Appium, Allure, or REST Assured.
2. **Modular**: Select the libraries your consumer needs.
3. **CI-safe by default**: External services, browsers, and devices are opt-in.
4. **Offline-first**: The default reference suite runs without external
   infrastructure.
5. **Agent-friendly**: Adaptation notes live in [AGENTS.md](AGENTS.md) and the
   module READMEs.

## A toolbox, not a home-made hammer

TestForge is assembled the way a good household toolbox is: the screwdriver and
the hammer you reach for every day, and the two pipe wrenches you need once a
year when a pipe leaks — ready, findable, and in the way of nothing until then.
Every tool in it is a proven open-source one; TestForge supplies the handle.

1. **A proven tool, never a home-made one.** k6, Schemathesis, PIT, diff-cover,
   EvoMaster, WireMock, Playwright, Appium — TestForge adds configuration,
   safety (nothing reaches a shared environment by accident) and evidence in
   one place. Its own code is the glue no tool provides.
2. **A rare tool costs nothing while it lies there.** Opt-in, off the default
   build, no traffic, no heavy dependency; unused, it reports NOT MEASURED
   rather than a pass.
3. **Every tool comes out the same way.** One command or one module, results in
   the run index, judged together by `testforge-quality`.
4. **Every tool has a card.** [docs/toolbox.md](docs/toolbox.md) lists the
   situations, the tool for each, where it lives here — and the compartments
   still empty.

## Architecture

A deliberately thin core plus optional modules. Modules plug in through Spring
Boot auto-configuration: putting one on the classpath is all it takes. TestForge
uses Spring Boot, JUnit 5, Playwright, Appium, WireMock, Testcontainers and
other established tools as integration points; it does not reimplement them.

```mermaid
flowchart LR
    Core["core\nScenarioContext + Waiter"]
    Data["module-data\nunique values + prepared fixtures"]
    Flow["module-flow\nstate-machine setup"]
    State["module-state\nstate recipes"]
    DB["module-db\nDB waits + schema drift"]
    DbContract["module-db-contract\nschema snapshot + compatibility gate"]
    Mock["module-mock\nscoped WireMock"]
    Http["module-http\nAPI client + correlation"]
    Kafka["module-kafka\nmessage probe"]
    Rabbit["module-rabbitmq\nmessage probe"]
    Contract["module-contract\nJSON contracts"]
    Monitor["module-contract-monitor\nKafka drift report"]
    ApiDiscovery["module-api-discovery\nOpenAPI catalog + shapes"]
    ApiCodegen["module-api-codegen\nOpenAPI records + clients"]
    ApiExplorer["module-api-explorer\nlive API map + runtime contract"]
    Web["module-web-playwright\nbrowser fixtures"]
    Mobile["module-mobile-appium\nmobile fixtures"]
    Examples["example-tests\nliving documentation"]

    Core --> Data
    Core --> Flow
    Core --> DB
    Core --> Mock
    Core --> Http
    Core --> Kafka
    Core --> Rabbit
    Core --> Contract
    Core --> ApiDiscovery
    DB --> DbContract
    ApiDiscovery --> ApiCodegen
    Http --> ApiCodegen
    ApiDiscovery --> ApiExplorer
    Http --> ApiExplorer
    Data --> State
    Flow --> State
    Kafka --> Monitor
    Contract --> Monitor
    ApiDiscovery --> Examples
    ApiCodegen --> Examples
    ApiExplorer --> Examples
    Web --> Examples
    Mobile --> Examples
    Http --> Examples
    State --> Examples
    DB --> Examples
    DbContract --> Examples
    Mock --> Examples
    Monitor --> Examples
```

| Module | What it gives you |
|---|---|
| [core](core) | Typed thread-local `ScenarioContext`, `Waiter` (polling instead of sleeps), config conventions |
| [module-contract](module-contract) | Lightweight JSON contract validation for API/queue/file payloads, useful for schema-drift checks |
| [module-contract-monitor](module-contract-monitor) | CI-style Kafka drift monitor: find messages, validate contracts, snapshot payload shape, report diffs |
| [module-api-discovery](module-api-discovery) | OpenAPI catalog and schema shape snapshots for endpoint/schema drift checks |
| [module-api-codegen](module-api-codegen) | OpenAPI-first Java records and typed `ApiClient` skeletons written to a generated source directory |
| [module-testgen](module-testgen) | Draft tests from OpenAPI and from module-security's scenario drafts: a language-neutral test model, what changed in it for tests, and four targets — JUnit over the modules, pytest, Playwright Test, a k6 load staircase — with review markers, a role per step and a WireMock mock to run them offline |
| [module-run](module-run) | `testforge run <job>`: tests in any language (pytest, Playwright, Jest) through a recording proxy to one allowlisted target, with the HAR of browser tests, judged with the same reports and numbers as a Java run |
| [module-api-explorer](module-api-explorer) | Runs an OpenAPI document against a live environment: safe-by-default calls, runtime contract report, per-operation observations |
| [module-data](module-data) | Per-run unique value registry and `%{variable}%` template rendering for data-heavy tests |
| [module-db](module-db) | `DbWaiter` for rows written asynchronously, SQL logging of every test query, `SchemaValidator` against schema drift |
| [module-db-contract](module-db-contract) | Schema snapshots, bounded diff, and a BREAKING/RISKY/NON_BREAKING/UNKNOWN compatibility gate for CI |
| [module-flow](module-flow) | Tiny state-machine runner for long business flows, with path logging and cycle guardrails |
| [module-state](module-state) | State recipes that drive `module-flow` and feed domain objects into `@Prepared` fixtures |
| [module-faults](module-faults) | Opt-in Toxiproxy scopes: isolated endpoints, latency, resets, outages and fault evidence |
| [module-load](module-load) | Opt-in k6 OSS runner: native thresholds, per-step capacity with a sustained-rate gate, process lifecycle, JSON/Markdown/HTML, optional [Prometheus/Grafana](infra/load) and optional [API → load composition](tools/api-load) |
| [module-http](module-http) | Preconfigured REST Assured specification: base URLs per environment, scenario scope and request id on every call, redacted logging, opt-in retry |
| [module-kafka](module-kafka) | Kafka message probe: bounded buffer, newest-first search, JSON-path filters; composes with `module-contract` |
| [module-security-audit](module-security-audit) | Internal three-layer audit aggregator foundation: profiles/plans, security-v1 reports and explicit trusted process adapters/CLI; no scanner adapters bundled |
| [module-quality](module-quality) | Judges a finished run: 15 dimensions with printed formulas (tests, contracts, data, security, reliability, coverage, …), baseline and run history, components and owners, a gate; `quality.md` / `.json`, a PR summary, OpenMetrics |
| [module-console](module-console) | Local web console over a project's runs: quality with formulas and evidence, load and capacity per step, all security findings, coverage (operations, roles, flow transitions, security checks), the release verdict and accepted risks, history and comparing runs, each run's artifacts, every module with whether the project uses it and its settings; a static one-file export for CI artifacts; starts, watches and cancels the jobs `testforge.yml` declares; accepts an issue, quarantines a failure or promotes the baseline as a previewed file change |
| [module-gherkin](module-gherkin) | Optional Cucumber steps over the modules: a scope per scenario, `${variables}`, HTTP steps through `ApiClient` |
| [module-rabbitmq](module-rabbitmq) | RabbitMQ message probe on a queue of its own (never takes a service's messages); confirmed, mandatory publisher |
| [module-mock](module-mock) | `ScopedMockClient` — scenario-scoped stubs on a **shared** WireMock, safe for parallel runs |
| [module-reporting](module-reporting) | Run-scoped artifact index (`manifest.json`, `summary.md`) every module publishes into, resource usage monitor, optional Allure attachments |
| [module-mail](module-mail) | Opt-in Mailpit scopes: unique recipients, captured content/attachments, isolated cleanup |
| [module-a11y](module-a11y) | Opt-in axe-core accessibility checks on an existing Playwright Page, adoption baseline and evidence |
| [module-web](module-web) | `PrewarmRunner` — visits key pages once per suite so UI tests never start against a cold environment |
| [module-web-playwright](module-web-playwright) | Playwright lifecycle: shared browser, per-test context, `Page` fixture, failure artifacts |
| [module-mobile-appium](module-mobile-appium) | Appium lifecycle: device matrix, session/driver fixtures, optional local node, failure artifacts |
| [tools/lighthouse](tools/lighthouse) | Explicit native Lighthouse CI performance budgets and local JSON/HTML reports |
| [tools/external-surface](tools/external-surface) | Opt-in external web inventory with Subfinder, httpx and Katana |
| [tools/spectral](tools/spectral) | Explicit OpenAPI security lint with Spectral and the OWASP API Top 10 ruleset, SARIF for the quality gate |
| [example-tests](example-tests) | Self-contained reference suite (WireMock + H2), runs offline |

## Start in a new project

From the application root on Linux or macOS with Python 3.9+ and curl, run

```sh
curl -qfsSL --proto '=https' https://github.com/MickeyOrlov/TestForge/releases/download/installer-v1.3.0/install.py | python3 -I -
```

This installs the shared CLI and project skills for Codex, Claude Code and
Cursor. The [installer](tools/recipes/install.md) verifies the archive SHA-256.
Git and pip are optional. The first JUnit build needs a JDK and Gradle
dependencies. To connect from an existing TestForge checkout instead, run

```sh
./forge install ../my-app
(cd ../my-app && ./.testforge/forge find "check API authorization" --starter)
```

For a project-local runtime use the command at the top of this README.

Append `--update` to upgrade an existing installation. Both modes support
[named scenarios](tools/recipes/scenarios.md) and live OpenAPI GET checks.
For a Git-based shared installation, keep the checkout available. Each application needs only the local
launcher, skill files and installation metadata. The commands below run from
the TestForge checkout.

Use [standalone recipes](tools/recipes/README.md) to create a small, editable
JUnit build alongside an application in any language. Each of the 28 QA modules has a local
fixture and a project check. Use `show <id>` for inputs and examples.
OpenAPI GET checks, PostgreSQL, Kafka, RabbitMQ and Appium have explicit live modes.

```bash
./forge find "check HTTP 200" --starter
./forge doctor http
./forge run http --demo --out ../qa-demo
./forge rerun ../qa-demo
```

Search by task in English or Russian. Add `--starter` for editable inputs and
run arguments. For multiple checks, `./forge init http db kafka --gate --out qa`
writes a draft plan and example configs. Review targets and supply project data
before running any checks. Use `./forge inspect ../my-app` optionally
for stack hints and existing project inputs.

[Project workflows](tools/recipes/workflows.md) covers generating a plan,
refreshing inputs while preserving edits, and combining results in a quality gate.
Run `./forge ci` locally for the build and recipe suites. Use `--quick` during development.

## Quick start

```bash
./gradlew build          # compiles everything and runs the example suite
./gradlew :example-tests:test
```

The example suite needs no external services: it spins up an embedded
WireMock as the "system under test" and an in-memory H2 as the "service
database".

## Use as a library

All production modules publish independently; `example-tests` is not an
artifact. The default development version is `1.5.0-SNAPSHOT`; the latest release is
`io.github.mickeyorlov.testforge:<module>:1.4.0` on GitHub Packages.

```bash
./gradlew publishTestForgeLibraries
./gradlew -p smoke-tests/library-consumer test
```

```groovy
repositories {
    maven { url = uri("/path/to/TestForge/build/test-maven-repository") }
    mavenCentral()
}

dependencies {
    testImplementation "io.testforge:module-http:1.5.0-SNAPSHOT"
    testImplementation "io.testforge:module-api-discovery:1.5.0-SNAPSHOT"
}
```

Project dependencies such as `core` are transitive. Spring Boot finds module
auto-configurations through the metadata packaged in each JAR. See
[Library consumption](docs/library-consumption.md) for local and remote
repository setup, IntelliJ import, GitHub Packages authentication, and direct
artifact URLs.

## Docker and CI

The repository has no long-running application container. The Docker image is a
CI runner image: Java 21 LTS, warmed Gradle dependencies, and Chromium for
Playwright-powered prewarm/browser examples.

```mermaid
flowchart TD
    Push["push / pull request"] --> Build["default build\n./gradlew build"]
    Build --> Offline["offline examples\nH2 + WireMock + in-memory fixtures"]
    Schedule["nightly / manual"] --> Heavy["heavy suites"]
    Heavy --> Containers["Testcontainers examples"]
    Heavy --> Browsers["Playwright browser examples"]
    Main["main / manual"] --> Docker["runner image build"]
    Docker --> Warm["Gradle cache + Chromium baked in"]
```

```bash
docker build -t testforge-runner .
docker run --rm -v "$PWD:/workspace" testforge-runner
docker compose run --rm testforge
```

CI follows the template definition of done:

- GitHub Actions runs `./gradlew build` on pushes and pull requests, uploads
  test reports, and can validate the Docker runner image on `main` or manually.
- GitLab CI runs the same build job for pushes and merge requests, has manual
  environment jobs (`-DtestEnv=<name>`), and includes a manual job that
  publishes the warmed runner image to the project registry.

## Configuration conventions

Everything lives under the `forge.*` prefix, one Spring profile per test
environment:

```yaml
# application-staging.yml
forge:
  wait:
    timeout: 30s
    poll-interval: 500ms
  mock:
    base-url: http://wiremock.staging.example.test:8080
    scope-json-path: "$.metadata.test_scope"
  db:
    log-sql: true
    repository-polling:
      enabled: false
  contract:
    fail-fast: false
    max-violations: 100
  contract-monitor:
    enabled: false
    output-dir: build/contract-monitor/current
    baseline-dir: build/contract-monitor/baseline
    fail-on-contract-violation: true
    fail-on-shape-diff: true
    fail-on-missing-message: true
  api-discovery:
    enabled: false
    output-dir: build/api-discovery/current
    baseline-dir: build/api-discovery/baseline
    fail-on-catalog-diff: true
    fail-on-shape-diff: true
    specs: {}
  api-codegen:
    enabled: false
    output-dir: build/generated/testforge
    base-package: io.testforge.generated
  data:
    max-template-depth: 10
  flow:
    timeout: 60s
    max-transitions: 100
    max-visits-per-state: 5
  state:
    target-tag-prefix: "state:"
  http:
    base-url: https://api.staging.example.test
    connect-timeout: 5s
    read-timeout: 30s
    correlation:
      header: X-Request-Id
    logging:
      bodies: true
      redact-headers: [authorization, cookie, x-api-key]
    retry:
      enabled: false
  kafka:
    enabled: false
    topics: []
    poll-timeout: 500ms
    max-messages-per-topic: 1000
  reporting:
    resource-monitor:
      enabled: false
      period: 2s
  prewarm:
    enabled: true
    urls:
      - https://staging.example.test/
  mobile:
    appium:
      enabled: false
      hub-url: http://localhost:4723
      default-device: android-local
      artifacts-on-failure: true
      artifacts-dir: build/appium-artifacts
      node:
        auto-start: false
        command: appium
        args: []
        startup-timeout: 30s
        status-path: /status
      devices:
        android-local:
          platform-name: Android
          device-name: emulator-5554
          automation-name: UiAutomator2
          app-path: /apps/demo.apk
```

Select an environment with `-DtestEnv=staging`; Gradle forwards it into forked
test JVMs as `spring.profiles.active`.

## Design rules

1. **The core stays thin.** If a class is useful to only one module, it lives
   in that module. The core earns a class only when two modules need it.
2. **No sleeps.** Anything asynchronous goes through `Waiter`/`DbWaiter`.
3. **Modules must work independently.** Verify selected artifacts in isolated
   consumer builds. The reference suite deliberately depends on all modules.
4. **Mock isolation comes from matchers, not from luck.** Scoped stubs match
   on a scenario id inside the request body; priority only decides who wins
   when a scoped stub and a default both match.
5. **Failures are loud.** No `ignoreFailures`, no swallowed assertion errors.
   The only deliberate exception: prewarm failure logs a warning and lets the
   suite run — a cold environment makes tests slower, not wrong.

## TestForge + Testcontainers + Pact

These are layers, not competitors. TestForge owns the test-side toolkit
(waits, scoped mocks, DB gray-box, flow setup, drift checks); Testcontainers
owns disposable infrastructure (broker/DB in CI — see
`PostgresSchemaValidationIT`); Pact / Spring Cloud Contract owns cross-team
provider/consumer contracts. `module-contract` deliberately stays a cheap
QA-side shape-drift check on real staging traffic — when two teams need a
verified API contract, reach for Pact.

```mermaid
flowchart TB
    Tests["JUnit / REST Assured / Playwright / Appium tests"]
    TF["TestForge\nopinionated test toolkit"]
    Infra["Testcontainers\nlocal infrastructure"]
    Contracts["Pact / SCC\ncross-team contracts"]
    System["System under test"]
    External["Shared staging services\nKafka, DB, WireMock"]

    Tests --> TF
    TF --> System
    TF --> External
    Tests --> Infra
    Tests --> Contracts
    Infra --> System
    Contracts --> System
```

## Roadmap

Project philosophy, module maturity, completed work, and planned scope live in
[docs/ROADMAP.md](docs/ROADMAP.md). Architecture diagrams live in
[docs/architecture.md](docs/architecture.md). The short implementation backlog lives in
[BACKLOG.md](BACKLOG.md). Adaptation and parallel execution guides live in
[docs/adaptation-checklist.md](docs/adaptation-checklist.md) and
[docs/parallel-tests.md](docs/parallel-tests.md).

## Changelog

Release history is in [CHANGELOG.md](CHANGELOG.md).

Business security policies, linked OpenAPI scenario drafts, structural policy reviews, typed business invariants/list isolation, coverage and declared field/owner/tenant/state/replay checks are documented in [module-security](module-security/README.md).

## License

Apache-2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
