# module-run

`testforge run <job>`: runs the tests of any language — pytest, Playwright Test, Jest, a shell script — and
leaves the run directory a Java run on the modules leaves, so `module-quality` judges both the same way.
No TestForge code goes into the target language: the tests read two environment variables and write JUnit XML.

Spec: issue #187, part 2, step R1.

## What a run does

1. Reads the job from the project's `testforge.yml`, exactly as the console reads it.
2. With `run.upstream`, starts an embedded WireMock reverse proxy on `127.0.0.1` that forwards every request
   to that one target of the job — and nowhere else — and gives its address to the command as
   `TESTFORGE_BASE_URL`. `TESTFORGE_RUN_ID` names the run directory.
3. Runs the declared command in the job's workdir, with its env and timeout (a timed-out job is stopped with
   every process it started).
4. Feeds each exchange the proxy completed to the producers a Java run has: `http-summary` (module-http), the
   contract guard and `api-coverage` (module-api-explorer), the passive security checks (module-security).
   Bodies stay in memory; the reports carry counts, shapes and rule names, never a value.
5. Copies the JUnit XML the command wrote during the run to `<run>/junit` (older files are left out and
   counted), writes `module-run/run.json` — what was measured and why the rest was not — and the manifest.

Without `run.upstream` only the JUnit XML is collected: functional and stability are measured, every
traffic dimension is NOT MEASURED, and `run.json` says why.

## Declaring a job

```yaml
# testforge.yml
jobs:
  api-pytest:
    title: Task API (pytest)
    kind: command
    command: ["pytest", "--junitxml=build/test-results/pytest.xml"]
    traffic: active
    targets: ["http://localhost:8080"]
    run:
      upstream: http://localhost:8080       # must have the origin of one of targets
      junit: [build/test-results]           # relative to the job's workdir; this is the default
      settings: testforge-run.yml           # optional
```

```yaml
# testforge-run.yml: the same forge.* keys a Java suite's application.yml holds
forge:
  api-discovery.specs.tasks.location: openapi/tasks.yaml   # relative to the directory testforge runs in
  contract-guard: { enabled: true }
  security.passive: { enabled: true, session-cookies: [SESSION] }
```

The tests call `TESTFORGE_BASE_URL` instead of the service: `base_url = os.environ["TESTFORGE_BASE_URL"]`,
`baseURL: process.env.TESTFORGE_BASE_URL`. The base path of `run.upstream` is part of what the proxy stands
for: with `upstream: http://localhost:8080/api`, a request to `$TESTFORGE_BASE_URL/tasks` reaches
`http://localhost:8080/api/tasks`.

## Running it

```bash
./gradlew :module-run:installDist
module-run/build/install/testforge/bin/testforge run api-pytest --project .
```

Options: `--project dir` (default `.`), `--artifacts dir` (default `build/testforge-artifacts`, relative to the
project), `--run-id id`. Exit codes: `0` the command passed, `1` it failed or timed out (the run directory
holds the evidence), `2` the job is not declared or not valid or could not start (nothing ran), `64` usage.

The verdict is the quality gate's. The command prints the line to judge the run with:

```bash
testforge-quality check --set junit-results=<run>/junit --set artifacts-root=<artifacts> --set run-id=<id>
```

`module-quality` reads pytest and Playwright / Jest JUnit XML with their own failure kinds and fingerprints
(assertion or error, stable across machines), so quarantines and history work for them as for Java.

In-process, with `forge.run.enabled=true`, the `TestforgeRun` bean starts jobs of `forge.run.project`.

## Limits

- Only traffic sent to `TESTFORGE_BASE_URL` is recorded. A test that calls the service directly, or follows
  an absolute `Location` to it, is not seen; the proxy never forwards anywhere but `run.upstream`, whatever
  URL a client asks it for.
- One upstream per job. Browser tests (Playwright HAR) and load runs are not recorded here: load is always
  run by `module-load`.
- When the upstream cannot be reached, the client gets WireMock's `500`; the run counts it as a transport
  error, as a Java run counts a refused connection.
