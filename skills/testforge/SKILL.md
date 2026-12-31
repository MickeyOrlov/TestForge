---
name: testforge
description: Prepare or run isolated TestForge QA checks for APIs, data, brokers, browser pages, test results and saved evidence.
---

Run from the application root. Use `./.testforge/forge` after installation,
or the absolute path to the shared checkout's `forge`. Start with
`./.testforge/forge find "<task>" --starter` in English or Russian. IDs work too.
Check the goal and any alternatives. Look at `variants` and preview the closest
scenario before editing generated Java. Use `api-explorer get` for several
documented GETs and `http` for a simple status check. For exact JSON and status
(including expected 4xx) use `scenario http json` and edit `http.json`.
Keep expectations independent of the run. Use queryEnv and headerEnv for
test bindings. Leave PUT disabled unless explicitly authorized for a
disposable target. Read diagnostic.failed for case IDs. For a named workflow use
`scenario <id>`, then `scenario <id> <name>` to preview. A `suggested` array
selects a preview only. Supply reviewed values via `--set field=value`.
Add `--out qa` to draft, `--gate` for quality and `--run` to execute.
For approved local OpenAPI GET checks use `scenario api-explorer get`,
supply bundled JSON or YAML, port, basePath, scope (/ for all paths) and
non-secret path/query parameters. Map declared headers via
`--set 'headerEnv={"X-Token":"TESTFORGE_HEADER_DEMO"}'` using test environment
variable names only. Check doctor advice for JDK 21 and Chromium. Report skipped
GETs and distinguish the gate verdict from overall status. Undeclared headers
are sent only with sendUndeclaredHeaders=true. Report `warning` and
`unsentHeaders`. To check that one user cannot read another user's objects use
`scenario api-explorer access`; only `denied` counts as proven. For a single check
use the starter. To find defects in a running local API use
`fuzz --port <port>` (real Schemathesis, GET only). Pass credentials with
`--header Authorization=TESTFORGE_HEADER_AUTH`, a real id for every path
parameter with `--param name=value`, and `--write` only when the user agrees
that the stand's data may change. Repeat each defect's `example` before
reporting it, and report `unreached`. To check that a second user cannot
change or delete the first user's objects use `isolation --port <port>` with
`--owner`/`--other` header mappings, `--param name=id` for the owner's objects,
and `--write` on a disposable stand; only `denied` is good and `open` is a
proven break. Adapt `templates` in a
fresh directory, provide files in `supply` and review `usage`. Check `doctor <id>`,
then pass `argv` directly to forge in that directory. Use `show <id>` for details.
If matches is empty, rephrase with a tool name or use `list`. Stack inspection
is optional. Use `inspect .` only for project hints. Review required inputs and
the local target before running. Never infer a live endpoint or credentials.
Use a fresh output directory on first run. Use `rerun <out>` for existing
snapshots or repeat the original command with `--update` to refresh them.
For several checks, use `init <id> <id> --gate --out qa`. Adapt files in `edit`
and provide `supply` under qa. Pass `validate` then `run` to forge from the original
directory. DRAFT confirms file creation only. Never count unchanged examples
as evidence about a project.
Report stoppedAt, diagnostic, skipped steps and evidence on failure. See tools/recipes/workflows.md in the shared checkout.

- HTTP 200 on an existing local service — `run http --port 8080 --path /health --out qa-http`.
- Operation catalog from trusted bundled JSON or YAML — `run api-discovery --spec openapi.json --out qa-api`.
- Check a sample against a schema — `run contract --schema schema.json --payload sample.json --out qa-contract`.
- For the other cards, use the JSON object in `show <id>` → `sample` as a
  starting point. Read `usage`, replace sample values with project inputs and
  save the object next to the files. Use `run <id> --config checks.json --out qa-check`.
- For a local database, broker or Appium session, use `live.sample` and
  `--live-config` only when the task calls for that interaction. Read the
  service notes in the checkout's tools/recipes/README.md. Never embed credentials in JSON.
- Run `prepare` to generate without testing. Rerun modified JUnit with
  `rerun qa-check`. Inputs are snapshots. Refresh them first.

Use `plan` in place of `run` for a dry run. Read status first. DEMO_PASSED,
PREPARED and NOT_MEASURED never establish product quality. Report only what the `check` field states. Give the user
the executed count and evidence paths. Keep input copies and logs private.
