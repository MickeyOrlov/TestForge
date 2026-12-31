# The toolbox

What is in the box, for which situation, and which compartments are still
empty. The principle is in the README ("A toolbox, not a home-made hammer");
the rule for adding to it is in [AGENTS.md](../AGENTS.md) ("Toolbox rule").

Assessed in November 2026 from each module's README and build file. A change
that adds, replaces or removes a tool updates its row here in the same commit.

**Status**

| Status | Meaning |
|---|---|
| adapter | a proven tool with a TestForge handle — the shape the box wants |
| reader | TestForge reads the tool's report; the project runs the tool |
| glue | TestForge's own code for a job no tool does — wiring, policy, evidence |
| alongside | used next to TestForge, deliberately not wrapped |
| own — review | TestForge's own code where a proven tool exists; needs a decision |
| empty | a situation with no tool in the box yet |

## Standalone recipes

[Local recipe engine](../tools/recipes/README.md) | Gradle and JUnit | `tools/recipes` | glue.
Use `python3 tools/recipes/forge.py list` for current project inputs and fixture coverage.

## Every day

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Call an HTTP API with environments, correlation, redacted logs | REST Assured | `module-http` | adapter |
| Act as a role without writing the login | REST Assured, OAuth2 / JWT | `module-auth` (token cache, `@AsUser`) | glue |
| Wait for something asynchronous, never sleep | Awaitility | `core` `Waiter`, `module-db` `DbWaiter` | adapter |
| Stub a downstream service per scenario, in parallel | WireMock | `module-mock` | adapter |
| Unique and templated test data | — | `module-data` | glue |
| Assert what the service persisted; capture its SQL | datasource-proxy | `module-db` | adapter |
| Wait for an event on Kafka / RabbitMQ; publish one | Spring Kafka, Spring AMQP | `module-kafka`, `module-rabbitmq` | adapter |
| Drive a browser | Playwright | `module-web-playwright` | adapter |
| Warm slow pages before a UI suite | Playwright | `module-web` | glue |
| Drive a mobile app on a device matrix | Appium | `module-mobile-appium` | adapter |
| Write acceptance tests as Gherkin | Cucumber | `module-gherkin` | adapter |
| Set up a complex business state step by step | — | `module-flow`, `module-state` | glue |
| Keep a run's evidence in one place; readable report | Allure (optional) | `module-reporting` (run index, `manifest.json`, `summary.md`) | glue |
| Disposable database or broker in CI | Testcontainers | `example-tests` (`PostgresSchemaValidationIT`) | alongside |

## Contracts and schemas

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Know what an OpenAPI document offers; catch its drift | swagger-parser | `module-api-discovery` | adapter |
| Check a JSON payload against a contract | networknt json-schema-validator | `module-contract` | adapter |
| Watch Kafka payloads drift from their contract | — | `module-contract-monitor` | glue |
| Check every API response against its document while tests run | — | `module-api-explorer` contract guard | glue |
| Keep WireMock stubs honest to the downstream's document | — | `module-api-explorer` stub contract | glue |
| Tell whether a schema change breaks a database consumer | SchemaCrawler | `module-db-contract` | adapter |
| Verified provider / consumer contract between teams | Pact, Spring Cloud Contract | — (README "TestForge + Testcontainers + Pact") | alongside |
| Typed Java clients and records from OpenAPI, over `ApiClient` | — (OpenAPI Generator alongside for rich `oneOf` / enum typing) | `module-api-codegen` | glue — [decided](toolbox-decisions.md#1-module-api-codegen-vs-openapi-generator) |
| Typed request and response bodies in generated TypeScript tests | openapi-typescript | — (types only, over Playwright's request context) | alongside — [decided](toolbox-decisions.md#4-the-template-engine-of-the-test-emitters-187-e0) |
| Draft tests from OpenAPI and reviewed scenario seeds: a language-neutral test model, its diff, tests in Java, Python and TypeScript, a k6 load script, a WireMock mock | JMustache (templates), WireMock (mock); the drafts run on JUnit, pytest with httpx, Playwright Test and k6 | `module-testgen` | adapter — [decided](toolbox-decisions.md#4-the-template-engine-of-the-test-emitters-187-e0) |
| Evidence from tests in any language: a recording reverse proxy and the HAR of browser tests, then the Java producers over both | WireMock (proxy), Playwright (`recordHar`) | `module-run` | adapter |

## Exploring, breaking, attacking

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Find defects across an API: chains, 500s, schema violations | EvoMaster, Schemathesis | `module-quality` reads their reports | reader |
| A deterministic, safe, diffable pass over an API's reads | — | `module-api-explorer` walker (frozen) | glue — [decided](toolbox-decisions.md#3-module-api-explorer-walker-vs-evomaster) |
| Which role gets into which operation | — | `module-api-explorer` access matrix | glue |
| Can a second user change/delete another's object (same-level cross-tenant) | Hadrian | `forge isolation` (own, measured) | glue — [decided](toolbox-decisions.md#5-forge-isolation-vs-hadrian) |
| Schema-aware fuzzing | Schemathesis | `forge fuzz` for any local API; `module-api-fuzz` for Java suites and gates; `module-security-audit` `SchemathesisAuditAdapter` runs the same fuzz run as a process | adapter |
| Black-box fuzzing with request chains, generated tests | EvoMaster | `module-quality` reads its WFC `report.json` | reader |
| Security issues visible in responses, no extra traffic | — | `module-security` passive checks | glue |
| Security weaknesses in an API description (OWASP API Top 10), no traffic | Spectral + OWASP API Security ruleset | `tools/spectral`; `module-quality` `static-analysis` reads its SARIF | adapter |
| Map an external web surface from a domain and reviewed origins | Subfinder, httpx, Katana | `tools/external-surface` | adapter |
| Find exposed TCP ports on approved IP addresses | Nmap | `tools/external-surface` network inventory; `module-security-audit` `NmapAuditAdapter` (declared exposure policy) | adapter |
| Active web / API security scan | OWASP ZAP | `module-security` (scoped ZAP, Docker); `module-security-audit` runs the same scan as a process | adapter |
| Vulnerable packages, misconfigurations and secrets in a service repository or image | Trivy | `module-security-audit` `TrivyAuditAdapter` (the `:licenseScan` pin, offline, never pulls) | adapter |
| Check headers on selected anonymous pages | Nuclei | `module-security` (pinned signed HTTP template and scoped gateway); `module-security-audit` `NucleiAuditAdapter` runs the same scan as a process | adapter |
| TLS: legacy protocols, weak ciphers, known TLS vulnerabilities, certificate | testssl.sh | `module-security` transport (pinned container); `module-security-audit` `TestsslAuditAdapter` runs the same assessment as a process | adapter |
| This run's own credentials leaking into artifacts, archives included | — | `module-security` pre-upload scan | glue — [decided](toolbox-decisions.md#2-artifact-secret-scan-vs-gitleaks) |
| Credentials of a known shape (cloud keys, vendor tokens) in artifacts | gitleaks | `module-quality` `static-analysis` reads its SARIF | reader |
| Vulnerable dependencies; static analysis of the product | Trivy, Grype, Semgrep, CodeQL, SpotBugs | `module-quality` `static-analysis` reads their SARIF | reader |
| Known vulnerabilities in what the published modules bring to a consumer | CycloneDX Gradle plugin (SBOM) + OSV-Scanner | root `:osvScan` (pinned container); `module-quality` `static-analysis` reads its SARIF | adapter |
| Licenses of what the published modules bring to a consumer (copyleft, forbidden, undeclared) | CycloneDX Gradle plugin (SBOM) + Trivy license scanner | root `:licenseScan` (pinned container, no network); `module-quality` `static-analysis` reads its SARIF. Not OSV-Scanner `--licenses`: 2.7.0 finds no license for SBOM input and writes none to SARIF | adapter |
| Network faults, latency, a dependency going down | Toxiproxy | `module-faults` | adapter |


## Browser checks

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Accessibility of a page | axe-core (official Playwright Java integration) | `module-a11y` | adapter |

## Performance

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Load an API with native thresholds | k6 | `module-load` | adapter |
| Generate a k6 client from OpenAPI | Grafana openapi-to-k6 | `tools/api-load` | adapter |
| Watch a load run live | Prometheus, Grafana | `infra/load` (pinned compose stack) | alongside |
| A test that got slower than its own history | — | `module-quality` `efficiency` | glue |
| Front-end performance budgets | Lighthouse CI | `tools/lighthouse` | adapter |

## Judging the run

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Is this build worse than the accepted one | — | `module-quality` (`testforge-quality check`) | glue |
| Can this build ship: absolute rules, unmeasured is unknown, accepted risks listed | — | `module-quality` (`testforge-quality release`) | glue |
| Did the load run hold its service levels | k6 (via `module-load`) | `module-quality` `load` reads its `report.json` | reader |
| Would the tests notice a change in the code | PIT | `module-quality` `mutation` | reader |
| Are the lines this change touched covered | diff-cover | `module-quality` `diff-coverage` | reader |
| Flaky tests, quarantine with an expiry | — | `module-quality` `stability`, `accepted @fingerprint` | glue |
| Group failures into categories | Allure categories | — (Allure's job) | alongside |

`module-quality` is TestForge's own code on purpose: the market review
([research/quality-oss-analysis.md](research/quality-oss-analysis.md),
[research/quality-dogfood-petclinic.md](research/quality-dogfood-petclinic.md))
found no server-less judge with a baseline, fingerprint quarantine and
TestForge's runtime signals. Coverage and mutation parsing overlap with
[uhafner/quality-monitor](https://github.com/uhafner/quality-monitor); worth
checking whether to read its model instead of keeping own parsers.

## Mail capture

| Situation | Tool | In TestForge | Status |
|---|---|---|---|
| Assert mail sent by the product | Mailpit | `module-mail` | adapter |

## Rare compartments — still empty

The pipe wrenches: needed rarely, needed at once when they are. Each would be
an opt-in adapter or reader; none is planned until a project needs it.

| Situation | Proven tool |
|---|---|
| Visual regression of a page | Playwright screenshots |
| AWS services a product depends on | LocalStack |
| Database migrations apply and roll back | Flyway, Liquibase |
| Realistic fake data | Datafaker |


## Decided

The three `own — review` rows were measured against the tool next to them
on real inputs — [toolbox-decisions.md](toolbox-decisions.md):

1. **`module-api-codegen` — keep, bounded.** OpenAPI Generator's client for
   petclinic did not compile; the own one did, at a sixth of the code, over
   `ApiClient`.
2. **Artifact secret scan — combine with gitleaks.** Each found what the other
   missed (this run's tokens vs credential shapes); together, eight of eight.
3. **`module-api-explorer` walker — keep, frozen.** Defect hunting belongs to
   EvoMaster and Schemathesis; the walker stays a deterministic, role-aware pass.

No row is `own — review` now. A new one gets a decision record the same way.
