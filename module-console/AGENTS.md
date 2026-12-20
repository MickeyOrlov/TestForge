# module-console: working on this module

Read the root [AGENTS.md](../AGENTS.md) first. This file is about *changing*
`module-console`; how to *use* it lives in [README.md](README.md).

**Scope:** `ConsoleFiles` (what is read and served), `ConsoleModules` and `modules.json` (the module catalog
against the project's build and configuration files), `ConsoleController` (the JSON API), `ConsoleJobs` (the
declared jobs), `JobRunner` (start, log, cancel), `ConsoleDecisions` and `TextDiff` (accept, quarantine, baseline as
previewed file changes), `ConsoleAudit`, `ConsoleExport` and `ConsoleExportCli` (the read-only views as one HTML file),
`ConsoleGenerate` and `GenerateController` (draft tests through the project's `testforge-testgen`, previewed file by
file, then written), `JobController`, `DecisionController`, `ConsoleGuardFilter`
(method, host, token and headers), `ConsoleApplication` (the launcher) and the page under
`src/main/resources/io/testforge/console/ui`. Spec: [issue #187](https://github.com/MickeyOrlov/TestForge/issues/187).

**May depend on:** nothing but Spring Boot web, Jackson and SnakeYAML — not even `core`. Other modules' reports are
read as plain JSON from files, never through their classes: a module that is not used leaves its view empty.

## Invariants (do not break)

- An API answer is a report file as its module wrote it, or a listing of files. The page may add up what it
  shows, never invent a number: a derived value (the mean of a history entry's scores) is labelled as such.
- The console reads, and starts only a job `testforge.yml` declares. No request carries a command, an argument,
  a target, a working directory or an environment value: it names a declared job, nothing more. The file is
  read, never written.
- The only `POST`s are a job's start, an execution's cancel, a decision's preview and apply and a generation's
  preview and apply, behind the session token and the same-origin checks in `ConsoleGuardFilter`. A new
  state-changing endpoint is a deliberate edit of `ConsoleGuardFilter.ACTIONS` with a refusal test, and goes
  through the same guard and the audit log.
- Generate runs only the project's `testforge-testgen` (`forge.console.testgen-command`), and never while a job
  or a baseline preview holds `ConsoleBusy`. A request names a spec listed in `testgen.yml` and a target per
  kind from a fixed list, nothing more: no path, argument or environment value. The preview generates into a
  temporary directory and changes nothing in the project. Apply writes exactly the previewed changes, only
  under `forge.testgen.output-dir` resolved inside the project, only while every touched file hashes as
  previewed and only when every target's check passed; never a commit, never `testforge.yml`. Only
  `test-model.json` and each target's `generated/` are replaced or pruned: a file the team owns is never
  overwritten. Every preview, write and refusal is in the audit log. The export has no Generate. A generation
  that made nothing deletes nothing. The preview shows every scenario draft as the report has it, a blocked one
  with its reason: the console reads that report, never the drafts file.
- A job with traffic starts only with `confirmTraffic`; one job at a time; cancel, timeout and shutdown end
  every process the job started (`JobRunner.kill`). Never a job's output or an environment value into the audit
  log.
- A decision writes one file, only after the page confirmed its preview and only while the file hashes as
  previewed; atomically; never a commit. An acceptance is accepted only for an issue the current
  `quality.json` reports, with reason, owner and a bounded `until`. The config edit inserts a line and is
  re-parsed: anything but exactly one more `accepted` entry refuses the write. Keep the entry format the one
  `QualityProperties` reads (`<key>  # <reason>; owner <owner>, until <date>`).
- The baseline comes from `testforge-quality baseline --to <temp>`, which reads the real history and baseline,
  records nothing and names the baseline file it would replace; the console never computes a baseline or
  guesses its path. A baseline preview and a job never overlap (`ConsoleBusy`); its process ends on every way
  out and on shutdown.
- A write follows links to the real file and refuses one outside the project.
- The Modules view shows settings, never changes them. Only `forge.*` keys are read from the project's
  configuration; a value whose key looks like a secret is `(hidden)` and a URL loses its user information
  before it leaves `ConsoleModules`. `modules.json` lists exactly the modules `settings.gradle` includes, each
  prefix one its module binds (`ModulesTest`): a new module gets its row in the same change.
- The export embeds what the GET API answers, read by the same classes, and nothing more: no session token,
  no decision state, no job execution, no HTML artifact. Its page asks for nothing (a CSP with only the inline
  script and style by hash, no `connect-src`) and every action answers "read-only" in it. Embedded JSON never
  holds `<`, `>` or `&` as themselves (`ConsoleExport.inlineJson`). The export inlines `history.js` by its
  top-level `export` declarations and drops `app.js`'s one import of it: keep both in that shape, or teach
  `ConsoleExport.script` the new one (`ExportTest` fails first).
- A file is served only through a manifest entry, resolved with links followed inside its run directory or,
  by `location`, inside the project. Never by a path taken from the request. Never HTML.
- No request leaves loopback: no CDN, font or script from elsewhere; the CSP in `ConsoleGuardFilter` says so.
- Text from a report reaches the page through `textContent` or an SVG attribute, never `innerHTML`.
- Off unless `forge.console.enabled` and a servlet web application: a test context with the module stays
  unchanged.

## Checks

`ConsoleFilesTest` (what is and is not served, ordering), `ConsoleApiTest` (the API, the guard and its token,
the page, the auto-configuration being off elsewhere), `JobsTest` (an undeclared command cannot run, a traffic
job waits for confirmation, cancel and timeout leave no process, one job at a time, the bounded log, the audit),
`DecisionsTest` (the diff is the only effect, reason/owner/expiry enforced, only reported issues, a file changed
since the preview is not overwritten, the edit in every layout of the config, the baseline through the command),
`ModulesTest` (the catalog matches the build, used from build files only, settings without a credential),
`GenerateTest` (a preview writes nothing and names each file's fate, the team's files kept, a changed file stops the
write, a failed check is not written, only listed specs and targets, an output directory outside the project or
linked out refused, one thing at a time),
`ExportTest` (one file, every answer, the policy's hashes match the inline code, a report cannot close the data
element, the budget, the CLI's arguments). After changing the page, export a real run and `node --check` its
inline script.

The API is held to `src/main/resources/io/testforge/console/openapi.yaml` by `ConsoleContractTest` (example-tests,
default build): the contract guard in `fail` mode, every operation called. A change to an answer, a status or a
path changes that document in the same commit; a new operation gets a call there, or the coverage check fails.

The page itself is judged by TestForge: `./gradlew :example-tests:consoleBrowserTest` (after
`:module-web-playwright:playwrightInstall`) runs `ConsoleBrowserIT` — every view, the file drawer and both dialogs
in Chromium over real reports (`example-tests/src/test/resources/console-project`), axe from module-a11y at
serious and above, no request outside the console and no console error; a job started and a traffic job left
unconfirmed from the page; an acceptance previewed and written; a generation previewed and written; the export
opened from disk, with no Generate in it. `ConsoleFixture` gives the project a `testgen.yml` and a
`bin/testforge-testgen` that runs this build's `TestgenCli`; `ConsoleGenerateRunIT` (default build, live with
`TESTFORGE_PYTHON`) generates a pytest project through the API and runs it from the console as a declared job. Run it after any
change to the page; a new view goes into its `VIEWS`. The same task runs `ConsoleScaleIT`: 1000 runs and 1000
history entries made from the real ones; the list of runs and a run's page drawn within a second, the API within
a second, and no view asking once per run (fewer than 50 requests). A view that needs "the newest run with X"
opens only runs whose listing names X's source (`artifacts(filter, source)`), never every manifest.

`./gradlew :example-tests:consoleZapTest` (the pinned ZAP image pulled; tag `containers`) runs `ConsoleZapIT`:
module-security's ZAP in `api` mode over this API's GET operations (the fixture's real run, artifact and
execution in place of path parameters) and in `baseline` mode over the page. Nothing at medium or above, every
route measured, the audit log unchanged by the scan. Run it after a change to the guard, the headers or an
answer; `ConsoleFixture` starts the console with the launcher's own `ConsoleApplication.DEFAULTS`. `ui/history.js` holds the History and Compare counts as pure
functions with no DOM: run them in node against real history entries after changing them. `node --check` the
page scripts after editing them; draw every view
against a real run directory before calling a change to the page done.
