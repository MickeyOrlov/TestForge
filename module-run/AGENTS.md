# module-run: working on this module

Read the root [AGENTS.md](../AGENTS.md) first. This file is about *changing* `module-run`; how to *use* it
lives in [README.md](README.md).

**Scope:** the `testforge` command and `testforge run <job>`: the recording reverse proxy, feeding its
exchanges to the existing producers, collecting JUnit XML, and the run directory. Spec: issue #187, R1.

**May depend on:** `module-console` (the jobs of `testforge.yml`, `ConsoleJobs`), `module-http`
(`HttpTrafficSummary`), `module-api-discovery` and `module-api-explorer` (`ContractGuard`,
`ContractGuardReporter`), `module-security` (`PassiveSecurityChecks`, `SecurityRunner`), `module-reporting`
(the run layout and manifest). WireMock comes straight from the version catalog.

## Invariants (do not break)

- **Same producers, same inputs.** A recorded run is judged like a Java run because it calls the very code
  the REST Assured filters call, with what those filters would pass: the absolute URL the client meant
  (upstream + path, never the proxy's), the path relative to the upstream's base for the guard, the response
  headers and the decompressed body. Never reimplement a report here. `RecordedRunExampleTest` holds the
  equality: every dimension's status and score, and the traffic dimensions' issues.
- **Nothing leaves the allowlist.** The proxy binds `127.0.0.1`, has one stub (`proxiedFrom(run.upstream)`),
  browser proxying off; `run.upstream` must match the origin of one of the job's `targets` (checked in
  `ConsoleJobs`, so the console and the command agree). `TestforgeRunTest` sends an absolute-form request
  for another host through the proxy and expects that host to see nothing.
- **Value-free.** No request journal, no recorded mappings, bodies only for the duration of one analysis.
  `run.json` holds counts, names and the upstream from `testforge.yml` — never env values or the command's
  output. `TestforgeRunTest` greps every written file for a secret the service returned.
- **A refused job starts nothing** and writes no run directory; a timed-out job leaves no process behind.
- **Settings are the file's, not the shell's:** `RunSettings` binds only `run.settings` and its own default,
  so no variable of the environment changes a verdict.
- Reporting is best-effort, as everywhere: a report that cannot be written never changes the command's exit
  code.

## Tests

Own: `TestforgeRunTest` (proxy and allowlist, reports and their value-freedom, JUnit freshness, timeout, the
command's refusals). Example: `RecordedRunExampleTest` (the same tests as a Java suite and with no TestForge
code, judged with the same numbers). Published JAR: `PublishedRunSmokeTest` in smoke-tests/library-consumer starts
the command with only what the POM brings. The job format's checks live in `module-console`'s `JobsTest`; failure
kinds of pytest and Playwright in `module-quality`'s `FailureTraceTest`.
