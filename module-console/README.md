# module-console

A local, read-only web console over one project's runs: the quality verdict
with every dimension's formula, facts and issues; load and capacity per step;
every security finding in one list; the release verdict with accepted risks;
and each run's artifacts as the evidence behind a number. Spec:
[issue #187](https://github.com/MickeyOrlov/TestForge/issues/187) (step B1).

It reads the files the other modules already write — `quality.json`,
`release.json`, the quality history and each run's `manifest.json` — and
nothing else. It runs no test, changes no file and makes no request beyond
loopback.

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

## Views

| View | Shows | Reads |
|---|---|---|
| Overview | gate verdict, mean score and its trend, measured N of M, release verdict, sustained capacity, new issues, every dimension | `quality.json`, `release.json`, history, the judged run's load `report.json` |
| Quality | each dimension's role, status, score, formula, facts, hint, issues (new / accepted) and baseline delta | `quality.json` |
| Load and capacity | outcome, k6 metrics and thresholds; per step offered vs successful requests/s, p95, errors, held or broke and why; sustained, breaking, peak; capacity history; the Grafana link | `module-load` `report.json`, history |
| Vulnerabilities | every finding most severe first, filtered by severity and engine; what each engine checked and did not | `module-security` `security-findings.json`, `module-security-audit` reports |
| Release | READY / NOT_READY / UNKNOWN, blockers, unmeasured, open issues per dimension, accepted risks with owner and expiry | `release.json` |
| History | every recorded run with its overall verdict and revision; score per dimension over the runs; flaky tests (passed on a retry, or passed and failed on one revision); tests and operations slower than their median; capacity per scenario and plan | history `run-*.json` |
| Compare two runs | any two recorded runs: scores and their change, tests whose outcome changed (broke, fixed, new, gone), durations and operation p95 recorded in both, capacity under the same plan or marked not comparable | history `run-*.json` |
| Runs and artifacts | each run's manifest; opens a listed JSON, Markdown or text file | `manifest.json` |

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

## Guarantees

- **Read-only.** Only `GET` and `HEAD` are answered; nothing writes a file.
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

## Not yet

Modules catalog and coverage views,
jobs (B3), decisions such as accepting an issue (B4), and a static export for
CI artifacts. See the delivery steps in the spec.
