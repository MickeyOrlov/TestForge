---
name: testforge
description: Prepare or run isolated TestForge QA checks for APIs, data, brokers, browser pages, test results and saved evidence.
---

Set TF to the absolute path of this checkout. From the application workspace run
`"$TF/forge" inspect .`. Use `show <id>` and `doctor <id>` on relevant cards.
Fall back to `list` if detection misses the stack. Review missing inputs and
the local target before running. Never infer a live endpoint or credentials.
Use a fresh output directory on first run. Use `rerun <out>` for existing
snapshots or repeat the original command with `--update` to refresh them.
For several checks, review `inspect . --write` output and the generated file,
then use `pipeline forge-plan.json --plan` before `pipeline forge-plan.json --out qa`.
Report stoppedAt and skipped steps on failure. See tools/recipes/workflows.md.

- HTTP 200 on an existing local service — `run http --port 8080 --path /health --out qa-http`.
- Operation catalog from trusted bundled JSON — `run api-discovery --spec openapi.json --out qa-api`.
- Check a sample against a schema — `run contract --schema schema.json --payload sample.json --out qa-contract`.
- For the other cards, use the JSON object in `show <id>` → `sample` as a
  starting point. Read `usage`, replace sample values with project inputs and
  save the object next to the files. Use `run <id> --config checks.json --out qa-check`.
- For a local database, broker or Appium session, use `live.sample` and
  `--live-config` only when the task calls for that interaction. Read the
  service notes in tools/recipes/README.md. Never embed credentials in JSON.
- Run `prepare` to generate without testing. Rerun modified JUnit with
  `"$TF/gradlew" -p qa-check test`. Inputs are snapshots. Refresh them first.

Use `plan` in place of `run` for a dry run. Read status first. DEMO_PASSED,
PREPARED and NOT_MEASURED never establish product quality. Report only what the `check` field states. Give the user
the executed count and evidence paths. Keep input copies and logs private.
