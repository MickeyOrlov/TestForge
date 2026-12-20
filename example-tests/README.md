# example-tests

The living documentation: one self-contained test per module idea. Runs
offline — an embedded WireMock plays the system under test, in-memory H2
plays the service database.

| Test | Demonstrates |
|---|---|
| `DataHelpersTest` | per-run unique values, `Generators` masks, `%{variable}%` templates |
| `PreparedDataTest` | `@Prepared` fixture injection backed by the prepared-object pool |
| `StateRecipePreparedDataTest` | `module-state` recipe driving `module-flow` and feeding `@Prepared` fixtures |
| `ScenarioContextCleanupTest` | `ScenarioContextExtension` auto-clear between tests on reused threads |
| `ScopedRequestTemplateTest` | payload template embeds the generated scope id; request lands on the scenario's stub |
| `StateDiffTest` | `StateSnapshot`/`StateDiff` side-effect DB assertions |
| `KafkaCollectorIntegrationTest` | live `KafkaPollingCollector` against embedded broker |
| `ContractMonitorExampleTest` | CI-style Kafka contract monitor: buffer message, validate contract, write shape/report artifacts |
| `ScopedMockIsolationTest` | scoped stubs on a shared mock don't leak between scenarios |
| `ApiExplorerExampleTest` | explores an OpenAPI document against embedded WireMock: availability map, runtime contract mismatches, deterministic artifacts |
| `ApiExplorerLiveIT` | the same pipeline against a public live API — `TESTFORGE_LIVE_API_BASE_URL=... ../gradlew :example-tests:liveApiTest` |
| `ApplicationIsolationTest` | a real Spring MVC service booted next to every module keeps Spring Boot's `ObjectMapper`, receives request bodies as sent under a header-scoped mock, and keeps the beans it declares |
| `ApiClientExampleTest` | `ApiClient` embeds the scenario scope and request id automatically; payloads stay untouched without an open scope |
| `ApiRetryExampleTest` | opt-in retry recovers a 503 on a safe method and never repeats a POST |
| `HttpRedactionTest` | credentials masked in headers, nested JSON and form bodies before anything is logged |
| `DbWaiterTest` | waiting for a row written asynchronously, without sleeps |
| `RepositoryPollingAspectTest` | using an opt-in repository waitBy... method backed by findBy... polling |
| `SchemaValidatorTest` | detecting drift between entity mappings and the real schema |
| `PostgresSchemaValidationIT` | same checks on real Postgres via Testcontainers — `../gradlew :example-tests:containersTest` (needs Docker) |
| `BrowserHarRunIT` | `testforge run` judging a Playwright Test job by its HAR as it judges the same calls through the proxy — `TESTFORGE_NODE_MODULES=… ../gradlew :example-tests:browsersTest --tests '*BrowserHarRunIT'` |
| `PlaywrightSmokeIT` | `Page` fixture injection + locator conventions on a real browser — `../gradlew :example-tests:browsersTest` |
| `AppiumWiringTest` | appium factory wiring and fail-fast configuration check, no device farm needed |
| `AppiumExtensionWiringTest` | mobile fixture injection for `AppiumSession`/`AppiumDriver` with a fake factory, no device needed |
| `JsonContractValidatorTest` | validating API/queue/file payloads against a neutral message template |
| `FlowRunnerTest` | state paths, role-based branching, `FlowStepDecorator` hooks |
| `KafkaProbeTest` | finding buffered Kafka messages and validating their contracts offline |
| `ResourceUsageMonitorTest` | collecting lightweight JVM resource metrics for run diagnostics |

```bash
../gradlew :example-tests:test
```

When you change a module's behaviour, update its example test in the same
commit — this suite is what keeps the README claims honest.
