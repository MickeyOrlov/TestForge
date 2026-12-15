# Project workflows

Set TF to the absolute path of a trusted TestForge checkout. Start in the
application directory with Python 3.9+ and JDK 21.

```sh
"$TF/forge" find "check HTTP 200"
"$TF/forge" show http
"$TF/forge" show http
"$TF/forge" doctor http
"$TF/forge" run http --port 8080 --path /health --out qa-http
"$TF/forge" rerun qa-http
"$TF/forge" run http --port 8080 --path /health --out qa-http --update
```

The HTTP example expects an existing local service returning 200.

## Choose a recipe

`find` matches English and Russian keywords against a local dictionary for
all 28 cards. It reads no application files and runs no checks. Exact IDs
also work. More specific groups of matching words rank first.

```sh
"$TF/forge" find "проверить авторизацию API" --limit 1
"$TF/forge" find "compare database snapshots"
"$TF/forge" find "OpenAPI"
```

Read `matches[].goal` to confirm the scope. Run the returned `next` subcommand
with forge to see the sample and required fields. Empty matches means the
query was unrecognized. Try a tool name or `list`. Avoid secrets in queries.

## Optional project inspection

Use `"$TF/forge" inspect .` when you need stack hints. Inspection
looks for stack hints in known manifests and reports evidence and missing inputs.
Review the suggestions, especially in monorepos. It runs no project commands.
`ready` counts input candidates. Service availability and Gradle resolution
remain untested until execution. Use `doctor web-playwright` for Chromium and
`doctor db --live` for required environment variable names.

## Compose checks

For cards with a config, start from the sample returned by `show <id>`.
Save project values in `.testforge/<id>.json` with file references relative
to that config. Keep private data and output directories out of version control.
With a matching config or one bundled OpenAPI 3 JSON spec, run
`"$TF/forge" inspect . --write` to create forge-plan.json once.
Review the generated steps before executing them. Supply ports explicitly.

Alternatively save this plan as forge-plan.json. Supply the two config files
using the db and kafka card examples. Those steps check local inputs.
Use `live_config` in place of `config` only for an explicitly selected,
isolated service with the corresponding live config format.

```json
{
  "steps": [
    {"id":"api","recipe":"http","inputs":{"port":8080,"path":"/health"}},
    {"recipe":"db","inputs":{"config":"orders.json"}},
    {"recipe":"kafka","inputs":{"config":"events.json"}},
    {"recipe":"quality","from":["api","db","kafka"]}
  ]
}
```

```sh
"$TF/forge" pipeline forge-plan.json --plan
"$TF/forge" pipeline forge-plan.json --out qa
"$TF/forge" pipeline forge-plan.json --out qa --update
```

Input paths resolve from the plan. Step IDs default to recipe names and must be
unique. The first failure stops execution. Read qa/pipeline.json for statuses,
skipped steps and JUnit paths. The quality step combines executed test cases
from the selected successful steps and requires at least one per source.
Skipped steps can have files left over from earlier runs. Use the current report.

## Repeat a check

`rerun qa/api` uses the generated build, current edits and saved inputs.
Repeat a run or prepare command with `--update` to regenerate the same recipe
and mode. Retain the local .testforge.json file and pipeline.json for a chain.
A generated file edited locally is preserved if its template and inputs produce
the same bytes as before. If both versions changed, the step stops before
writing generated files. Use a fresh directory to compare versions or change
the set of steps or files. Earlier successful steps remain updated.
Previous JUnit, project and discovery evidence moves to build/previous-*
inside each reused consumer. These archives can contain sensitive data.

## Local verification

From TestForge run `./forge ci --quick` for Python tests, Gradle build and
a contract-to-quality workflow including edit preservation and a failing payload.
`./forge ci` adds all 28 demos and project checks including negative cases.
The full suite needs Chromium and loopback access. Inspect the returned stage logs.
Use `--offline` with a warm Gradle cache. It controls Gradle dependency resolution
only. Neither command starts GitHub Actions.

## Context measurement

Install tiktoken separately for this optional benchmark. Run
`python3 tools/recipes/measure_context.py path/to/pyproject.toml path/to/package.json path/to/pom.xml`.
Each file is inspected alone in an empty directory. Counts use o200k_base.

| Manifest | Manifest plus forge list | forge inspect | Reduction |
|---|---:|---:|---:|
| [FastAPI template](https://github.com/fastapi/full-stack-fastapi-template) backend/pyproject.toml | 1645 | 166 | 89.9% |
| [Next.js](https://github.com/vercel/next.js) examples/with-typescript/package.json | 1063 | 127 | 88.1% |
| [Spring Petclinic](https://github.com/spring-projects/spring-petclinic) pom.xml | 4371 | 157 | 96.4% |

This measures input for selecting a card. It excludes later card reads, generated
code, test logs, model output and billing. The compact response omits manifest details.

Separate smoke checks covered the FastAPI first-steps endpoint and its OpenAPI
document, a Chromium heading assertion on the Next.js example, and a quality
check on saved Petclinic REST validator JUnit XML. The Spring service was offline.
