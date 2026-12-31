# TestForge recipe engine

Use a trusted TestForge checkout, Python 3.9+ on Linux/macOS, and JDK 21.
No pip installation is required. Set TF to the path of the checkout.
The first build downloads Gradle and dependencies. Later calls may use
`--offline` with a warm Gradle cache. No package registry credentials are required.

Use [forge install](install.md) for a project-local launcher and agent skills.
See [project workflows](workflows.md) for `inspect`, `pipeline`, `rerun`, `--update` and local CI.

## Local integration contract v1

Invoke `python3 "$TF/tools/recipes/forge.py"` with an argument array from
the application workspace. Paths are relative to that workspace. Card links
and fixture paths are relative to TF. Parse one JSON object on stdout with
integer `version` and string `status`. Help is human-readable.

| Arguments | Result |
|---|---|
| `find "check API authorization"` | Up to three ranked matches with ID, goal, inputs, live support and next command. Use `--limit 1` through `--limit 10`. |
| `find "check API authorization" --starter` | One match by default with variants, run arguments, templates and required files. Preview suggested scenarios first. Explicit live OpenAPI GET queries return a live configuration. Review all values before execution. |
| `scenario http` | List named checks and their cases. See [scenario examples](scenarios.md). |
| `scenario http json --out qa-orders` | Draft [status and full JSON checks](scenarios.md#check-status-and-full-json) for local API cases including expected errors. |
| `scenario http probes --set port=8080 --out qa --run` | Run readiness and liveness steps against a reviewed test service. |
| `init http db --gate --out qa` | DRAFT in a new directory. Edit the samples and supply inputs before validation. |
| `fuzz --port 8080` | Find defects in a local API with Schemathesis. See [the guide](fuzz.md). Needs no JDK. |
| `isolation --port 8080 --write` | Check a second user cannot change or delete the first user's objects. See [the guide](isolation.md). Needs no JDK. |
| `inspect .` | Optional project scan for stack hints and input candidates. |
| `install ../app` | INSTALLED with destination and changed paths. Add `--dry-run` for a PLAN. |
| `list` | Recipe IDs, goals and project input names. The live flag indicates an additional service mode. |
| `show db` | Module closure, source example, fixture and guide. |
| `doctor` | Checks the local wrapper, Java, JDK and available tools. Add a recipe ID for its specific prerequisites. Gradle resolves its JDK 21 toolchain and dependencies at build time. |
| `plan http --port 8080 --path /health` | Validate input and return mode and module closure without creating files. |
| `prepare db --demo --out qa-db` | Materialize an editable local build with its own H2 fixture. |
| `run http --demo --out qa-wiremock` | Prepare and run a WireMock check including request correlation. |
| `run http --port 8080 --path /health --out qa-http` | Expect 200 from GET on 127.0.0.1. No redirects. Path defaults to /health. |
| `run api-discovery --spec openapi.json --out qa-api` | Catalog a bundled OpenAPI 3 JSON or YAML snapshot. At least one operation is required. |
| `run contract --schema schema.json --payload sample.json --out qa-json` | Check a sample against a bundled JSON Schema. |

Use `--demo` for a repository example on any card. Each demo exercises one
selected fixture, often a module unit test. For instance, the browser journal
fixture tests diagnostic bookkeeping without driving a browser. Use the
card's example for the full integration. Demo fixtures can reference
package-private internals and are tied to the source version.

Choose a new directory on first use. The engine executes the
checkout's Gradle wrapper, publishing selected artifacts into the generated
directory's .local-maven. It does not publish remotely. To rerun after editing
the JUnit sources use `"$TF/forge" rerun qa-http`. Regenerate on a new
machine or configure a persistent Maven repository. JSON files are private
snapshots, not live links. Refresh them when the source changes.

Use only trusted, non-sensitive inputs and reviewed local endpoints. External
references should be bundled in advance. The reference check is a convenience,
not a sandbox. Keep logs, input copies and test reports local. This runner
executes trusted code with the caller's permissions. Do not expose it directly
as a network service.

## Using a project configuration

All 28 QA modules support a project check. HTTP, discovery and contract use
the flags above. For the other 25, read `show <id>` and copy only its
`sample` object into a local JSON file. The `fields` object gives required
types. Extra or missing fields are errors. File names inside the config are
relative to its directory. Supply UTF-8 files. Maps and lists contain strings.

For example, run a quality gate against the application's own JUnit XML.

```bash
python3 "$TF/tools/recipes/forge.py" show quality
printf '%s\n' '{"junit":"build/test-results/test/TEST-orders.xml","minTests":1}' > checks.json
python3 "$TF/tools/recipes/forge.py" plan quality --config checks.json
python3 "$TF/tools/recipes/forge.py" run quality --config checks.json --out qa-quality
```

The generated project contains an editable ProjectTest, an ignored inputs/
directory with a private snapshot, and build/project/ for supporting evidence
when produced. Use prepare instead of run to stop before tests. Each project
check has a limited scope, named in `check`. A successful import or preflight
only establishes what that check says. The first 20 output files are listed
with artifactCount and artifactRoot. Keep all generated inputs and evidence
private. Use `--update` to refresh the same managed check.

| Recipe | What the project check does |
|---|---|
| api-codegen | Generate and compile Java clients from bundled OpenAPI 3 JSON or YAML. |
| api-explorer | Compare a saved JSON response and status with a documented METHOD /path. |
| api-fuzz | Strip user info and mask query values in a list of captured URLs. No active fuzzing. |
| auth | GET a trusted local path with TESTFORGE_ROLE_TOKEN from the environment, with redirects disabled. |
| contract-monitor | Fail on a shape difference between two captured JSON messages. |
| data | Render a fixture with string variables using the module's template syntax. |
| db | Query a header-bearing CSV in private H2. Column names use simple SQL identifiers. |
| db-contract | Compare two TestForge schema v2 files and fail on any difference. |
| faults | Validate named routes against an exact Toxiproxy allowlist without altering traffic. |
| flow | Replay a deterministic map of transitions and compare the resulting path. |
| gherkin | Resolve scenario variables in feature text. No Cucumber execution. |
| kafka, rabbitmq | Match a JSON array of records with channel, key and value. Use the Kafka topic or RabbitMQ exchange for channel and the message or routing key for key. |
| load | Check a k6 legacy handleSummary capture for p95, failed or empty thresholds and dropped iterations. No traffic generation. |
| mail | Fetch a known Mailpit message from a local API and verify the sole recipient and subject. |
| mobile-appium | Resolve a device from a camelCase AppiumProperties JSON file. |
| mock | Compare an observed GET path against a WireMock path matcher. |
| quality | Gate one JUnit XML file with a positive minimum executed test count. |
| reporting | Create a run manifest and summary containing one UTF-8 text report. |
| security | Inspect saved headers and body as a passive synthetic GET response. |
| security-audit | Check recorded v1 report status, completeness, measurement and profile. |
| state | Resolve state tags and check the target against an allowed list. |
| web | Warm a trusted local HTTP page and require 200. This engine follows redirects. |
| web-playwright | Check visible text on a local Chromium page with same-origin requests. |
| a11y | Check a trusted HTML snapshot offline in Chromium with axe. |

In `doctor`, `java` is the active launcher. `jdk21` indicates availability,
`jdk21Active` checks the current compiler and runtime, and `advice` includes
a shell command to select the detected JDK when needed. For Chromium the
driver bundle supplies the expected revision. A cold Gradle cache uses the
pinned revision for this Playwright version. An unknown revision returns
`installed: null`.

Install the matching Chromium for a11y and web-playwright with
`./gradlew :module-web-playwright:playwrightInstall` in the TestForge checkout.

### Local service alternatives

Five cards also expose `live.sample` and `live.fields`. Pass the selected
object separately via `--live-config` in place of `--config`. Only use owned,
isolated test services. Other HTTP recipes already use local endpoints with
their normal inputs. Gradle offline mode does not turn off service calls.

- api-explorer checks [documented GETs on a local application](workflows.md#check-a-local-openapi-service).
- db uses a loopback PostgreSQL port and a parameterized value comparison.
  Set TESTFORGE_DB_USER and TESTFORGE_DB_PASSWORD for a read-only test account.
  Use an unqualified table on its search path and a simple column name.
- kafka uses a local plaintext bootstrap server with an isolated group and
  no auto-commit. The broker must advertise reachable local endpoints.
- rabbitmq uses TESTFORGE_RABBIT_USER and TESTFORGE_RABBIT_PASSWORD for the
  default virtual host and an exclusive auto-deleting queue.
- mobile-appium starts an actual session using the selected matrix entry
  and checks the initial screen source. Use a trusted disposable test device.
  Supply a loopback HTTP hubUrl in the matrix. The session closes after use.

For either broker create the topic or exchange ahead of time. Start the
recipe asynchronously, wait for `<out>/build/project/ready`, then trigger
the application action. The probe waits up to 30 seconds for a new matching
event. It does not publish an event itself. Check process exit as well as
the marker so a failed startup cannot leave the caller waiting indefinitely.

## Interpreting a result

- Exit 0 for OK, INSTALLED, DRAFT, READY, PLAN, PREPARED, DEMO_PASSED or PASSED.
  Only PASSED refers to a project check. A successful first catalog does
  not establish baseline compatibility or verify the running service.
- Exit 1 for ERROR (invalid request or local I/O), BLOCKED (launcher),
  NOT_MEASURED (missing evidence or all skipped) and FAILED (build or test).
  Inspect stage and log when present. A build failure is not a product defect.
- Runs return output directory, recipe, module list and mode. Completed
  checks include executed count and JUnit paths. Discovery adds report path
  and operation count. A consumer should ignore additional fields.

## Verification

Run `python3 tools/recipes/test_engine.py` for fast checks and
`python3 tools/recipes/acceptance.py` to build every consumer in a fresh
temporary directory and exercise both passing and failing project inputs.
Use `--demos http db` to narrow the demo set.

Run `python3 tools/recipes/project_acceptance.py` for the other 25 project
checks, including Chromium, captured data and a local Appium protocol fixture.
Supply individual IDs to narrow this run. Live broker and PostgreSQL services
are outside this CI suite.
