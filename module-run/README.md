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
   Bodies stay in memory; the reports carry counts, shapes and rule names, never a value. With `run.har`, the
   calls browser tests recorded in HAR files go the same way.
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
      har: [test-results]                   # optional: HAR files of browser tests, see below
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

## Browser tests: run.har

A page usually calls its API by the API's own address, past `TESTFORGE_BASE_URL`. Let the tests record a HAR and name
where they leave it; `run.upstream` still says which service is judged. In Playwright Test a HAR belongs to a
browser context and is written when the context closes, so give each test its own file, or the last one wins:

```ts
// fixtures.ts: import { test, expect } from here instead of from @playwright/test
import { test as base } from "@playwright/test";

export const test = base.extend({
  contextOptions: async ({ contextOptions }, use, testInfo) => {
    await use({
      ...contextOptions,
      recordHar: { path: testInfo.outputPath("api.har"), urlFilter: `${process.env.API_URL}/**` },
    });
  },
});
export { expect } from "@playwright/test";
```

`testInfo.outputPath` is under `test-results`, hence `har: [test-results]`. `urlFilter` keeps other hosts out of the
file. Leave `content` and `mode` at their defaults for a `.har` file (`embed`, `full`). A context the test opens
itself takes `recordHar` in `browser.newContext` and must be closed with `await context.close()`.

**The HAR is a secret.** It holds cookies, tokens and bodies in clear text and stays on disk where your tests put it.
TestForge reads it and keeps none of it; do not upload it as a CI artifact (`test-results` is often uploaded whole),
commit it or attach it to a report.

What is judged, and what is only counted in `run.json` under `har`:

| Entry | Where it goes |
|---|---|
| a call to `run.upstream`, under its base path: `fetch`, XHR, `context.request` | `judged`: http-summary, contract guard, api-coverage, passive security |
| the same request already seen by the recording proxy | `throughProxy` |
| any other host, port or path | `elsewhere` |
| a navigation, script, style, image, font or frame, a CORS preflight | `pageTraffic` |
| answered by the test (`route.fulfill`) or by the browser's cache | `answeredLocally` |
| aborted, or blocked by the browser (CORS) | `noResponse`; a refused or reset connection is judged, as a transport error |

**One request counts once.** Every response of the recording proxy carries `TestForge-Proxy` with a value random for
each run. An entry with that value, or with the proxy's address, is the proxy's and is left out — also when a page is
rerouted to the proxy or the browser uses it as its own. An entry without a response cannot carry the mark: do not set
`TESTFORGE_BASE_URL` as the browser's proxy server.

What a HAR cannot show is NOT MEASURED, with the reason in `run.json`:

- `har`: no file written during the run, an older one only, or a file left out — cut short, not a HAR, above 64 MiB, a
  link out of the job's workdir. A file counts whole or not at all.
- `har-bodies`: calls whose response body is not in the file — `content: "omit"` or `"attach"`, or a body the page did
  not read before it closed. They count in http-summary only; with no body at all the contract guard, api-coverage and
  security are not measured. A `.zip` HAR is not read.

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

- Only traffic sent to `TESTFORGE_BASE_URL`, or recorded in a HAR, is judged. Any other test that calls the service
  directly, or follows an absolute `Location` to it, is not seen; the proxy never forwards anywhere but `run.upstream`, whatever
  URL a client asks it for.
- One upstream per job. Load runs are not recorded here: load is always run by `module-load`.
- A page that takes JSON files from the API's own host by `fetch` looks like a page that calls the API: give
  `run.upstream` the API's base path. Whether a request is the page's own is read from `Sec-Fetch-Dest`; without it
  (plain HTTP to a remote host, Chromium under `page.route`) from `Accept` and the response's type.
- A browser pointed at `TESTFORGE_BASE_URL` itself passes everything through the proxy, which cannot tell pages and
  preflights from calls: let the page call the API directly and record a HAR.
- A service worker's answer and its own request are two entries: block service workers (`serviceWorkers: "block"`).
- When the upstream cannot be reached, the client gets WireMock's `500`; the run counts it as a transport
  error, as a Java run counts a refused connection.
