# Project workflows

After [installation](install.md), use `./.testforge/forge` in place of
`"$TF/forge"` below. For direct use, set TF to the absolute path of a trusted TestForge checkout. Start in the
application directory with Python 3.9+ and JDK 21.

```sh
"$TF/forge" find "check HTTP 200" --starter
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

### Get a starter in one call

`"$TF/forge" find "проверить авторизацию API" --starter` returns the best
match by default. Change `--limit` to compare more. Review the goal and usage,
save each `templates` entry under its filename in a new working directory,
adapt the values, and provide any files in `supply`. Pass `argv` as arguments
to forge from that directory. The auth example requires TESTFORGE_ROLE_TOKEN
in the environment. The `live` flag describes capability only. Starter arguments
always use the default mode. Some default checks contact local services.

## Optional project inspection

Use `"$TF/forge" inspect .` when you need stack hints. Inspection
looks for stack hints in known manifests and reports evidence and missing inputs.
Review the suggestions, especially in monorepos. It runs no project commands.
`ready` counts input candidates. Service availability and Gradle resolution
remain untested until execution. Use `doctor web-playwright` for Chromium and
`doctor db --live` for required environment variable names.

## Compose checks

```sh
"$TF/forge" init http db kafka --gate --out qa
# Edit qa/forge-plan.json, qa/db.json and qa/kafka.json for your application.
# Provide qa/orders.csv and qa/kafka-records.json or change the file references.
"$TF/forge" pipeline qa/forge-plan.json --plan
"$TF/forge" pipeline qa/forge-plan.json --out qa/results
```

`init` requires a new directory. DRAFT confirms creation only. Paths in
`edit` and `supply` are relative to that directory. Invoke the returned
`validate` and `run` argument arrays from the original directory. A plan
checks input structure and file availability. Review all values before use.
Use `--live db` to draft PostgreSQL settings explicitly. Repeat `--live` per
selected service. Use `--gate` to append quality for all preceding steps.
Use a handwritten plan for repeated IDs with distinct step names.
Keep output directories and private project inputs out of version control.

### Other ways to create a plan

For cards with a config, start from the sample returned by `show <id>`.
Save project values in `.testforge/<id>.json` with file references relative
to that config. Keep private data and output directories out of version control.
With a matching config or one bundled OpenAPI 3 JSON or YAML spec, run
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

## Check a local OpenAPI service

Use a reviewed, bundled OpenAPI 3 JSON or YAML document from a disposable local
test service. From the application root with forge installed, run

```sh
./.testforge/forge init api-explorer --live api-explorer --gate --out qa
# Save the spec in qa/openapi.json. Edit qa/api-explorer.live.json.
./.testforge/forge pipeline qa/forge-plan.json --plan
./.testforge/forge pipeline qa/forge-plan.json --out qa/results
```

Set `port`, the application context `basePath` (e.g. /petclinic), the
documented path prefix `scope` (e.g. /api), `parameters` (a map such as
`{"ownerId":"1","petId":"1"}`) and `maxRequests` (1–200). Only approved
loopback GETs are sent. The client ignores spec servers and rejects redirects.
Use simple non-secret path and query values. For declared headers, set
`headerEnv` as described in [named scenarios](scenarios.md#check-a-running-local-api). Required unsupported inputs, missing
values, requests with bodies and the request limit produce explicit skips in
build/project/live.json. Check the skipped count even on success. A zero-call
run, non-2xx response or contract mismatch fails the step.

Quality reads JUnit and the selected current steps' contract guard, API coverage,
event shape, database diff, saved k6 metrics, passive findings and flow evidence. Captured responses count toward
contract checks only. Live coverage uses the entire spec as denominator.
Read the quality step's `quality.overall` and `quality.gate` separately. A WARN
in a report-only dimension can accompany a passing gate. A failed preceding
step still stops the pipeline. Inspect its own evidence in that case.

## Repeat a check

`rerun qa/api` uses the generated build, current edits and saved inputs.
Wait for preparation to finish. If the local module binaries or POMs are missing,
`rerun` republishes the selected libraries from the current runtime before testing.
The result includes `"repair": "publish-local"` in this case. This preserves
edited tests. The local recipe repository omits source and Javadoc jars.
Gradle reuses unchanged compilation outputs and always executes the test task.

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

With tiktoken installed, run `python3 tools/recipes/measure_context.py --tasks`.
For the original starter implementation, on the 28 fixed queries in task_queries.json, the total o200k_base count
for CLI replies fell from 6,570 tokens for `find --limit 1` plus `show` to
3,326 for `find --starter` (49.4% fewer). Both paths check the expected
top result. The starter omits source links, fixture metadata and live
examples. These regression queries measure output size only. They do
not estimate retrieval accuracy on unseen tasks or whole-session cost.

### Optional stack inspection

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
