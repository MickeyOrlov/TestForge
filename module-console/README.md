# module-console

A local web console over one project's runs: the quality verdict
with every dimension's formula, facts and issues; load and capacity per step;
every security finding in one list; the release verdict with accepted risks;
each run's artifacts as the evidence behind a number; and the jobs the
project declares, started, watched and cancelled from the page; and
decisions — accept an issue, quarantine a failure, promote the baseline — as
file changes you see as a diff first. Spec:
[issue #187](https://github.com/MickeyOrlov/TestForge/issues/187) (steps B1–B4).

It reads the files the other modules already write — `quality.json`,
`release.json`, the quality history and each run's `manifest.json`. It runs
only a job declared in `testforge.yml` (and `testforge-quality baseline` for a
baseline preview); it writes only its audit log and a decision you confirmed
after seeing its diff. It commits nothing and makes no request beyond loopback.

## Run it

```bash
./gradlew :module-console:installDist
module-console/build/install/testforge-console/bin/testforge-console path/to/project
```

Then open <http://127.0.0.1:8787>. The project directory defaults to the
current one. With the defaults below it reads what `module-quality` and
`module-reporting` write when left alone; a project that moved them says so:

```bash
testforge-console path/to/project \
  --forge.console.quality-dir=build/quality \
  --forge.console.runs-dir=build/testforge-artifacts \
  --forge.console.history-dir=build/quality/history \
  --server.port=8787
```

| Property | Default | Meaning |
|---|---|---|
| `forge.console.root` | `.` | the project directory; the first bare argument sets it |
| `forge.console.quality-dir` | `build/quality` | `forge.quality.output-dir`: `quality.json`, `release.json` |
| `forge.console.runs-dir` | `build/testforge-artifacts` | the run index root, `forge.quality.artifacts-root` |
| `forge.console.history-dir` | `build/quality/history` | `forge.quality.history.dir`: `run-*.json` |
| `forge.console.max-file-bytes` | 5 MiB | a larger artifact is listed, never served |
| `forge.console.allowed-hosts` | `localhost`, `127.0.0.1`, `[::1]` | `Host` names the console answers to |
| `forge.console.jobs-file` | `testforge.yml` | the jobs the console may start |
| `forge.console.audit-file` | `build/testforge-console/audit.jsonl` | one line per start, cancel, timeout, finish and refusal |
| `forge.console.max-log-lines` | 2000 | newest output lines kept per job run |
| `forge.console.quality-config` | `quality.yml` | the forge.quality YAML that accept and quarantine edit |
| `forge.console.quality-command` | none | `testforge-quality` — a name on `PATH` or a path in the project — for promoting the baseline; it needs `baseline --to` (module-quality 1.4); without it there is no promotion |
| `forge.console.max-accept-days` | 90 | the furthest `until` an acceptance may have |
| `forge.console.testgen-config` | `testgen.yml` | the project's `forge.api-discovery.specs` and `forge.testgen` for Generate; its `forge.testgen.output-dir` is the only directory Generate writes to |
| `forge.console.testgen-command` | none | `testforge-testgen` (`./gradlew :module-testgen:installDist`) — a name on `PATH` or a path in the project; without it there is no Generate |

## Views

| View | Shows | Reads |
|---|---|---|
| Overview | gate verdict, mean score and its trend, measured N of M, release verdict, sustained capacity, new issues, every dimension | `quality.json`, `release.json`, history, the judged run's load `report.json` |
| Quality | each dimension's role, status, score, formula, facts, hint, issues (new / accepted) and baseline delta; accept, quarantine, promote to baseline | `quality.json`, the quality config |
| Load and capacity | outcome, k6 metrics and thresholds; per step offered vs successful requests/s, p95, errors, held or broke and why; sustained, breaking, peak; capacity history; the Grafana link | `module-load` `report.json`, history |
| Vulnerabilities | every finding most severe first, filtered by severity and engine; what each engine checked and did not | `module-security` `security-findings.json`, `module-security-audit` reports |
| Coverage | operations reached per document and the ones never called; the access matrix, role by operation, with each violation; flow transitions taken and not; changed lines and mutants; each security check measured, not measured (and why) or not applicable. A missing report shows its dimension NOT MEASURED with the reason | `quality.json`, the judged run's `api-coverage.json`, `access-matrix.json`, `flow-coverage.json`, `security-findings.json` |
| Release | READY / NOT_READY / UNKNOWN, blockers, unmeasured, open issues per dimension, accepted risks with owner and expiry | `release.json` |
| History | every recorded run with its overall verdict and revision; score per dimension over the runs; flaky tests (passed on a retry, or passed and failed on one revision); tests and operations slower than their median; capacity per scenario and plan | history `run-*.json` |
| Compare two runs | any two recorded runs: scores and their change, tests whose outcome changed (broke, fixed, new, gone), durations and operation p95 recorded in both, capacity under the same plan or marked not comparable | history `run-*.json` |
| Runs and artifacts | each run's manifest; opens a listed JSON, Markdown or text file | `manifest.json` |
| Modules | every TestForge module: what it is for and which tool it wraps; whether a build file of the project depends on it (and which); its `forge.*` settings from the project's `application*.yml` / `.properties` under `src/*/resources` and the quality config, read-only; what its dimensions said in the judged run, or why they are NOT MEASURED; the files it left in the run; its declared jobs; its README | the catalog in the console, the project's build and configuration files, `quality.json`, the judged run's manifest, `testforge.yml` |
| Jobs | the declared jobs with kind, environment, traffic and targets; start one, watch its output, cancel it; the runs it left | `testforge.yml` |
| Generate | the API documents to generate from, a target per kind (API and contract: Java, Python, TypeScript; load: k6), then every file the generation would write with what happens to it, each target's own check, what changed for tests and the diff; the write | `testgen.yml`, the output of `testforge-testgen` |

A setting whose key looks like a secret (`password`, `secret`, `token`, `credential`, `private`, `api-key`,
`cookie`, …) is shown as `(hidden)`, and a URL loses its user information; only `forge.*` keys are read at all.
A key under no module's prefix is listed as one no module reads — often a typo. The project is read to six
directories deep, skipping `build`, `target`, `node_modules` and hidden directories.

## Jobs

The console starts only what `testforge.yml` declares — a file reviewed in
the repository like any other code:

```yaml
jobs:
  example-tests:
    title: Example tests
    kind: gradle                 # gradle | quality | security-audit | load | command
    command: ["./gradlew", "--no-daemon", ":example-tests:test"]   # a list: never a shell line
    environment: local
    traffic: none                # none | passive | active; load and security-audit must say
  shop-load:
    kind: load
    traffic: active
    targets: ["http://127.0.0.1:8080"]   # required unless traffic is none; shown before it starts
    command: ["./gradlew", "--no-daemon", ":example-tests:loadTest"]
    timeout: 20m                 # default 30m, at most 6h
    workdir: .                   # inside the project
    env: { CI: "true" }          # added to the console's environment
  api-pytest:
    kind: command
    traffic: active
    targets: ["http://127.0.0.1:8080"]
    command: ["pytest", "--junitxml=build/test-results/pytest.xml"]
    run:                         # for `testforge run api-pytest` (module-run); checked here, used there
      upstream: http://127.0.0.1:8080   # the origin of one of targets: the recording proxy forwards there only
      junit: [build/test-results]
      har: [test-results]               # optional: HAR files of browser tests; needs upstream
      settings: testforge-run.yml
```

- No request adds a job, edits a command, a target or a budget: the page
  only names a declared job. A job the file gets wrong (a shell line, an
  unknown key, traffic without targets, a workdir outside the project) is
  left out and the reason shown.
- A job with passive or active traffic starts only after its targets are
  confirmed on the page. The targets themselves are guarded where the job's
  own module guards them (the security audit's allowlist, the load module's
  policy); the console shows them, it does not widen them.
- One job runs at a time. Cancel, a timeout or stopping the console ends the
  job and every process it started. Gradle's daemon is shared and outlives a
  job: declare `--no-daemon` where that matters.
- The page keeps the newest `max-log-lines` lines of output, as the job wrote
  them (escape sequences removed). The output is the job's own: it is never
  written to the audit log.

The judged run is the one `quality.json` names (`runId`, comma-separated for
several JVMs); without a quality report, the newest run that is not a gate's
own. A view with nothing to read says what to run, never an empty chart.

History and Compare count from the entries `testforge-quality check` records
in `forge.quality.history.dir` — nothing else; with no history directory
configured they say how to switch it on. A count the entries do not hold
directly says how it was taken: the mean of a run's recorded scores; "slower"
as the newest value against the median of at least three earlier runs that
recorded it. The gate's own verdicts (`stability`, `efficiency`, `load`)
stay in `quality.json`.

## Decisions

Each decision changes one file, and you see that change as a unified diff
before anything is written. It is written only when you confirm the preview
and the file is still as previewed (otherwise: preview again). Nothing is
committed — review it with `git diff` and commit it like any other change.

| Decision | Changes | Rules |
|---|---|---|
| Accept an issue | one line added to `forge.quality.accepted` in `quality-config`: `"<dimension> <issue>  # <reason>; owner <owner>, until <date>"` | the issue is one the current `quality.json` reports; reason, owner and `until` required; `until` after today and at most `max-accept-days` away; not while a live acceptance exists |
| Quarantine a failure | the same line pinned to the failure: `"functional <test> @<fingerprint>  # …"` | a failed test whose fingerprint `quality.json` lists; any other failure of it is new again |
| Promote to baseline | the baseline file, replaced | `testforge-quality baseline --to` proposes it from the real inputs (history and current baseline included), records nothing and names the baseline file the gate reads; not while a job runs, and no job starts meanwhile |

The configuration is edited in place: one line inserted where the list is
(or the list started under `forge.quality`), comments, order and line endings
kept. The edited file is parsed again and written only if it is the same
configuration plus exactly that entry. An inline list (`accepted: ["…"]`) or
mapping is not edited: make it a block first. A linked config or baseline file
is changed where it lives, and refused when that is outside the project. `module-quality` reads the entry
as any other — the release lists its owner.

## Generate

Draft tests from one of the project's API documents without leaving the console. Choose a document of
`testgen.yml` and a target per kind — API and contract tests in Java (JUnit 5), Python (pytest) or TypeScript
(Playwright Test), and the k6 load staircase — then preview:

```yaml
# testgen.yml
forge:
  api-discovery:
    specs:
      tasks:
        location: file:openapi/tasks.yaml
  testgen:
    output-dir: generated-tests      # the only directory Generate writes to, inside the project
```

The console runs the project's `testforge-testgen` into a temporary directory, with the project's current
`test-model.json` as the baseline, and shows every file with what would happen to it:

| Action | Means |
|---|---|
| new | not in the project yet: written |
| replaced | `test-model.json` or a file of a target's `generated/`, which TestForge owns: replaced |
| deleted | a file of a target's `generated/` the new generation no longer has |
| kept | a test or scaffold the team already has: never overwritten, whatever the generator would write |
| unchanged | the same bytes: left as it is |

When `forge.testgen.scenario-drafts` names the drafts of
[module-security](../docs/business-scenario-generation.md) for that document, the preview lists each of them: the
calls it makes and whether it became a test. A blocked draft says why it gave none, and one that did says what a
person still writes by hand. A drafts file that cannot be used stops the generation: the page shows the reason,
there is nothing to write, and the project's generated files stay.

With it come each target's own check (`javac`, a Python import and lint, `tsc --noEmit`, `k6 inspect`), what
changed for tests (`BREAKING` / `RISKY`) and the diff. Nothing is written until you confirm; then exactly that
preview is written, only while every file it touches is as it was previewed, and never when a target's check
failed. Nothing is committed. A generated test carries review markers that fail until a person fills them in;
run it from Jobs through a job `testforge.yml` declares for it — the console never writes that file.

A request names a document of `testgen.yml` and targets from the list, nothing else: no path, argument or setting
reaches the command. A generation and a job never overlap. Every preview, write and refusal is in the audit log.

## Guarantees

- **Reads, starts a declared job, writes a previewed decision or generation.** `GET` and
  `HEAD` read; the only `POST`s start a declared job, cancel one, preview a
  decision or write a previewed one, preview a generation or write a previewed one, and need the session token the page
  reads from `/api/session` plus, where the browser sends them, a same-origin
  `Origin` and `Sec-Fetch-Site`. A page on another site can neither read the
  token nor send the header: the console grants no CORS. Every start, cancel,
  timeout, finish, decision preview, decision, generation preview, generation
  and refusal is appended to the audit log.
- **Loopback.** It binds to `127.0.0.1`, and refuses any `Host` outside
  `allowed-hosts` (a page elsewhere cannot reach it through DNS rebinding).
- **Only listed files.** An artifact is served only when a run's manifest
  lists it and its file resolves (links followed) inside that run directory
  or, through its `location`, inside the project. HTML is never served: it
  would run on the console's origin.
- **Strict page.** A Content Security Policy without inline script or style,
  no frame, no referrer. The page is plain ES modules with no third-party
  code and no build step; every value from a report reaches it as text.
- **Off elsewhere.** Only the launcher sets `forge.console.enabled`; any other
  application with this module on its classpath is left as it was.

## API

The page reads and acts through a JSON API under `/api`, described in OpenAPI and served by the console itself
at `/api/openapi.yaml` (20 operations). Reports are passed through as their modules wrote them; the console's own
answers are described field by field. `ConsoleContractTest` in example-tests calls every operation through
`ApiClient` with module-api-explorer's contract guard in `fail` mode, so a response that drifts from the
document — a field added, dropped or retyped, a status not declared — fails the default build.

The same document drives an OWASP ZAP scan of the console through module-security
(`./gradlew :example-tests:consoleZapTest`, the pinned image pulled first): `api` mode over its GET operations
with the reviewed CRLF and reflected-XSS rules, `baseline` mode over the page and its scripts. Nothing at medium
or above may be found, every route must be measured, and the scan must not start a job or write a decision. The
last run found three informational alerts and nothing else: comments in the page scripts (10027) and the session
token answer `/api/session` is there to give (10112).

## Static export

The read-only views as one HTML file, for a CI artifact or a link in a review:

```bash
testforge-console export path/to/project --to build/testforge-console/console.html
```

It takes the same `--forge.console.*` settings and prints one JSON line naming the file (exit 0; 64 on a wrong
argument; 1 when the file could not be written). The file needs no server and asks for nothing: the page, its
style and script are inlined, every answer the views read is embedded, and its Content Security Policy allows
only that inline code (by hash) and no connection. Opened from disk, it shows what the console would have shown
when it was written: Overview, Quality, Load, Vulnerabilities, Coverage, Release, History, Compare, Runs and
artifacts, Modules, and the declared jobs.

- **Read-only.** No session token is embedded and no control works: no start, cancel, accept, quarantine or
  promotion. The page says so where they would be. Generate is not in it at all, neither as a view nor as a link.
- **What is embedded.** The answers of the API, the manifests of up to 200 newest runs, and the served artifacts
  of the judged runs first, then newer runs, until `--max-bytes` (25 MiB by default). A file left out says so
  where it is opened; the JSON line counts them (`leftOut`). HTML artifacts are never embedded, as never served.
- **Where it ends up.** Upload it like any other report. It holds what the reports hold — scores, issue keys,
  finding targets, file contents the manifest lists, the project's `forge.*` settings with secret-looking values
  hidden — so share it only as widely as those reports.

## For a team

A team shares the console without a server. The CI runs the tests and the gate, then exports the console;
everyone opens that run's file. The whole job, with the history kept between runs, is
[docs/examples/quality-gate.github-actions.yml](../docs/examples/quality-gate.github-actions.yml).

| Question | Answer |
|---|---|
| Who sees a run | whoever may download the CI run's artifacts. In a public GitHub repository that is every signed-in user: do not upload the export there unless the reports themselves may be public |
| What they see | the run, the trends and comparisons over the history the CI kept, and the evidence of up to 200 runs whose files are in that job — in a fresh CI job, its own run |
| Who starts a job | the CI, on a push or a pull request. A local console starts the same declared jobs on its owner's machine |
| How a decision is made | one person previews and writes it in a local console, or edits the file by hand, then opens a pull request. The change is one readable diff (one line for an acceptance), the review is the approval, and the next CI run is judged by it |
| Who decided what | the pull request and the commit. The audit log stays on one machine and names the owner of an acceptance, not who wrote it |

**Do not put a running console on the network**, behind a login proxy included. It has no accounts or roles: whoever
opens the page gets the session token, and with it can start the declared jobs and write to the project's files as the
user who runs it. The loopback bind and `allowed-hosts` are there for that reason.

## Not yet

A shared server, read-only or with jobs through the CI and decisions as pull requests written by the console. It waits
for a team that finds the exported runs are not enough; see step B6 of the spec.
