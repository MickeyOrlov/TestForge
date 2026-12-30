# Named QA scenarios

Each recipe has at least two named checks. Use the launcher installed in the
application or run the checkout's forge with the same arguments. No stack
inspection is needed. List options, preview settings and execute separately.

```sh
./.testforge/forge scenario http
./.testforge/forge scenario http probes --set port=8080
./.testforge/forge scenario http probes --set port=8080 --out qa-probes --run
```

The example requires local /ready and /live endpoints returning HTTP 200.
Paths supplied with `--set` resolve from your working directory. File names
in edited configs resolve from that config. Use a fresh output directory.
Supply numbers, maps and lists as JSON. Plain string values need only shell
quoting. Do not pass credentials as arguments.

## Check status and full JSON

Draft expectations for a reviewed local test service from your application root.

```sh
./.testforge/forge find "HTTP JSON 4xx" --starter
./.testforge/forge scenario http json --set port=8080 --out qa-orders
# Edit qa-orders/http.json using independent fixtures or documented expectations.
./.testforge/forge pipeline qa-orders/forge-plan.json --plan
./.testforge/forge pipeline qa-orders/forge-plan.json --out qa-orders/results
```

Each of the 1–100 cases becomes one JUnit test. Give each a unique, public
`id` of up to 60 letters (ASCII), digits, underscores or hyphens. The check
compares status and the entire JSON tree, including extra keys, array order
and nulls. Object key order and whitespace are ignored. Use non-sensitive
fixtures because expected bodies are copied into the generated project.

```json
{
  "port": 8080,
  "cases": [
    {"id": "found", "path": "/orders/42", "status": 200, "json": {"id": 42},
     "queryEnv": {"region": "TESTFORGE_QUERY_REGION"},
     "headerEnv": {"X-Token": "TESTFORGE_HEADER_DEMO"}},
    {"id": "missing", "path": "/orders/missing", "status": 404, "json": {"error": "missing"}}
  ]
}
```

Supply environment values to the test process. Query values may appear in
service logs. Use disposable test data. GET is the default, paths use
127.0.0.1 and redirects are disabled. A bodyless `"method": "PUT"` requires
both top-level `"allowPut": true` and `TESTFORGE_ALLOW_PUT=1`. Only use it
on an approved disposable service. Inspect `diagnostic.failed` for the first
ten failing IDs. Use `--update` after editing the original config.

## Check two payloads against a shared schema

```sh
./.testforge/forge scenario contract compatibility --out qa-contract --gate \
  --set schema=schemas/order.json
# Supply qa-contract/previous.json and qa-contract/current.json.
./.testforge/forge pipeline qa-contract/forge-plan.json --plan
./.testforge/forge pipeline qa-contract/forge-plan.json --out qa-contract/results
```

For multiple cases, `--set` applies to every case. To customize them independently
omit `--run`, edit the generated JSON, then execute the returned `validate` and
`run` argument arrays. Duplicate a step with a unique ID and separate config
to extend a plan. When using a quality gate add the ID to its `from` list.
Rerun an unchanged step with `rerun qa-contract/results/contract-previous`.
After changing the source input, repeat the pipeline with `--update`.

## Check a running local API

Only use an approved, disposable local service and a trusted bundled OpenAPI
3 JSON or YAML document. The Petclinic example assumes the app is already running,
the database contains the example IDs and openapi.json is in the current folder.

```sh
./.testforge/forge scenario api-explorer get --out qa-api --gate --run \
  --set spec=openapi.json --set port=9966 --set basePath=/petclinic --set scope=/api \
  --set 'parameters={"ownerId":"1","petId":"1","petTypeId":"1","specialtyId":"1","vetId":"1","visitId":"1"}'
```

For a spec with paths such as /items use `--set scope=/`. The default /api
selects paths in the spec before basePath is added. Direct .yaml and .yml
inputs also work with discovery, codegen and config files. Use one document
with scalar keys and JSON-compatible values. Bundle external references
first. Explicit tags, duplicate keys and merge keys are rejected.

For a documented header such as X-Token, arrange for a test-only environment
variable to be available to Gradle. Add this option to the command above.

```sh
--set 'headerEnv={"X-Token":"TESTFORGE_HEADER_DEMO"}'
```

By default only declared header parameters receive matching values, ignoring
case. Headers that no called operation declares are listed in `unsentHeaders`.
Many services check credentials in middleware and never mention them in the
spec (FastAPI does this). Add `--set sendUndeclaredHeaders=true` to send every
configured header to every selected operation of the local service.
Supported names are X-*, Authorization and Accept-Language. This does not
resolve OpenAPI security schemes. Values must be printable ASCII. Use
TESTFORGE_HEADER_ names with uppercase letters, digits and underscores.
Keep secrets out of parameters, command lines and saved inputs. Use only a
trusted service and spec. Avoid debug HTTP logging and responses echoing secrets.

Read checked, skipped and failed operations in
`qa-api/results/api-explorer/build/project/live.json`. This check sends no
writes and follows no redirects. A successful response check does not
establish business correctness. A spec generated by the service itself
can share its mistakes. Prefer an independently reviewed spec for regressions.

`bodiesChecked` counts responses whose body the spec describes. At 0 a passing
run compared status codes and media types only, and the result says so in
`warning`.

## Check that one user cannot read another user's objects

Create the objects as the first user and pass their IDs. The second user
requests the same objects and must get 403 or 404. No Gradle project of
your own is needed.

```sh
./.testforge/forge scenario api-explorer access --out qa-access --run \
  --set spec=openapi.json --set port=8000 --set scope=/api \
  --set 'parameters={"order_id":"<an ID the first user owns>"}' \
  --set 'headerEnv={"X-API-Key":"TESTFORGE_HEADER_KEY","X-User":"TESTFORGE_HEADER_OWNER"}' \
  --set 'otherHeaderEnv={"X-User":"TESTFORGE_HEADER_OTHER"}'
```

`otherHeaderEnv` overrides `headerEnv`, so a shared key is named once. Read
`access` in live.json for each operation with a supplied path parameter.

- `denied` is a refusal of an object the first user did read.
- `open` is a nonempty 2xx for the second user. The check fails with
  `ACCESS_OPEN`. Leave out the parameters of objects shared on purpose.
- `not compared` and `not proven` are not passes. The first user got no 2xx,
  or the second one got an empty body or another status. A 401 is one of
  these, since it means the credentials were not accepted at all.

`ACCESS_NOT_PROVEN` means that nothing was compared, or that no protected route
accepted the second user, who may simply have bad credentials. Keep a protected
list route in scope for that control. Public routes do not count. Only GETs are sent, so writes stay unchecked. Contract
findings are recorded and do not fail this scenario.

## Interpret the result

- `OK` lists the choices. `PLAN` previews templates. `DRAFT` writes inputs.
  None of these statuses establish that tests ran.
- `--run` writes a draft, validates it and invokes the existing runner.
  `--offline` affects Gradle dependencies only. Local services may be required.
  If input validation fails, edit the draft and use `pipeline` to continue.
- `PASSED` covers the executed steps only. Check `executed`, individual
  `steps`, skipped GETs and the quality report. Gate PASS can accompany a
  report-only warning. The scenario `live` flag denotes a separate live
  config. Default HTTP, auth, mail and web checks also use local services.
- On failure use `stoppedAt`, `diagnostic.code`, `diagnostic.action` when
  available, JUnit XML and the Gradle log. `BUILD_FAILED` concerns setup or
  compilation. `CHECK_FAILED` means JUnit reported a failure. Review the
  assertion and the input before diagnosing the application.
- Use `show <id>` for sample values, available scenarios and troubleshooting.
  Keep reports and inputs private. The current pipeline report identifies
  outputs from this invocation.

## Verification

Run `python3 tools/recipes/test_scenarios.py` for catalog checks and
`python3 tools/recipes/scenario_acceptance.py --execute` for non-live variants
against local samples and HTTP stand-ins. The latter requires JDK 21, the
matching Chromium and loopback access. Explicit live configurations are
validated as plans only in this suite. Test services must be provided separately.
