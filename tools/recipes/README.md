# TestForge recipe engine

Use a trusted TestForge checkout, Python 3.9+ on Linux/macOS, and JDK 21.
No pip installation is required. Set TF to the path of the checkout.
The first build downloads Gradle and dependencies. Later calls may use
`--offline` with a warm Gradle cache. No package registry credentials are required.

## Local integration contract v1

Invoke `python3 "$TF/tools/recipes/forge.py"` with an argument array from
the application workspace. Paths are relative to that workspace. Card links
and fixture paths are relative to TF. Parse one JSON object on stdout with
integer `version` and string `status`. Help is human-readable.

| Arguments | Result |
|---|---|
| `list` | Recipe IDs, goals and project input names. Empty inputs means demo only. |
| `show db` | Module closure, source example, fixture and guide. |
| `doctor` | Checks the local wrapper and Java launcher. Gradle resolves its JDK 21 toolchain and dependencies at build time. |
| `plan http --port 8080 --path /health` | Validate input and return mode and module closure without creating files. |
| `prepare db --demo --out qa-db` | Materialize an editable local build with its own H2 fixture. |
| `run http --demo --out qa-wiremock` | Prepare and run a WireMock check including request correlation. |
| `run http --port 8080 --path /health --out qa-http` | Expect 200 from GET on 127.0.0.1. No redirects. Path defaults to /health. |
| `run api-discovery --spec openapi.json --out qa-api` | Catalog a bundled OpenAPI 3 JSON snapshot. At least one operation is required. |
| `run contract --schema schema.json --payload sample.json --out qa-json` | Check a sample against a bundled JSON Schema. |

Use `--demo` for a repository example on any card. Each demo exercises one
selected fixture, often a module unit test. For instance, the browser journal
fixture tests diagnostic bookkeeping without driving a browser. Use the
card's example for the full integration. Demo fixtures can reference
package-private internals and are tied to the source version.

Choose a new directory for each prepare or run. The engine executes the
checkout's Gradle wrapper, publishing selected artifacts into the generated
directory's .local-maven. It does not publish remotely. To rerun after editing
the JUnit sources use `"$TF/gradlew" -p qa-http test`. Regenerate on a new
machine or configure a persistent Maven repository. JSON files are private
snapshots, not live links. Refresh them when the source changes.

Use only trusted, non-sensitive inputs and reviewed local endpoints. External
references should be bundled in advance. The reference check is a convenience,
not a sandbox. Keep logs, input copies and test reports local. This runner
executes trusted code with the caller's permissions. Do not expose it directly
as a network service.

## Interpreting a result

- Exit 0 for OK, READY, PLAN, PREPARED, DEMO_PASSED or PASSED.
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
