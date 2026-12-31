# Toolbox decisions: own code next to a proven tool

[docs/toolbox.md](toolbox.md) listed three places where TestForge has its own
code although an established open-source tool exists. Each was checked on real
inputs in November 2026 — keep, wrap or replace — in the manner of
[api-fuzz-prototype-analysis.md](api-fuzz-prototype-analysis.md). The harness
and the probes live outside the repository (`~/Documents/quality-dogfood`).

| Own code | Tool it was measured against | Decision |
|---|---|---|
| `module-api-codegen` | OpenAPI Generator 7.27.0 | **keep**, bounded; OpenAPI Generator alongside for rich typing |
| `module-security` artifact secret scan | gitleaks 8.30.1 | **combine**: keep the own scan, add gitleaks' report as an input |
| `module-api-explorer` walker | EvoMaster 6.2.0 | **keep, frozen**: defect hunting belongs to fuzzers |
| `module-testgen` emitters (#187 E0) | JMustache, FreeMarker, Handlebars.java, Pebble, jte, StringTemplate | **adopt JMustache**; no own template code |
| HTTP calls in generated Python and TypeScript tests (#187 E0) | openapi-python-client 0.30.0, openapi-typescript 7.13.0, @hey-api/openapi-ts 0.99.0 | **keep** httpx and Playwright's request context; openapi-typescript alongside for types |

## 1. `module-api-codegen` vs OpenAPI Generator

Both generated Java REST Assured clients from spring-petclinic-rest's document
(`openapi.yml`, 37 operations). OpenAPI Generator: `-g java --library
rest-assured`, Jackson, Jakarta, `useRecords=true`.

| | `module-api-codegen` | OpenAPI Generator |
|---|---|---|
| Compiles | **yes** (its own compile check) | **no** — it copies `x-field-extra-annotation`, which names petclinic's own validator class, into the client |
| Size | 27 files, 1151 lines | 36 files, 7444 lines |
| Models | Java records | mutable classes; `useRecords` is not applied by this generator |
| A call | `owners.getOwner(1)` over `ApiClient` — the project's auth, correlation, logging and contract guard apply | its own `RequestSpecBuilder` plumbing, `getOwner().ownerIdPath(1).execute(…)` |
| On top | compile check with file:line errors; "what regeneration changed" for tests (BREAKING / RISKY) | — |
| Ahead | — | typed `oneOf` / `anyOf` and enums (here: `Object` and the wire scalar, with a report warning) |

**Decision: keep.** The module's value is TestForge-specific — clients that
are `ApiClient` calls, records, and a regeneration diff written for the tests
that compile against it — and the established generator did not produce
compiling code for a real document without tuning. Bounds: no race to
OpenAPI Generator's feature list. A project that needs rich `oneOf` / enum
typing uses OpenAPI Generator alongside; its `rest-assured` clients take a
`Supplier<RequestSpecBuilder>`, and a builder can start from the project's
spec with `new RequestSpecBuilder().addRequestSpecification(apiClient.request())`.

## 2. Artifact secret scan vs gitleaks

Eight fake leaks planted in an artifacts folder (fake values of the right
shape, never real secrets), scanned by `SecurityArtifactScanner` with the
project's role token registered, and by `gitleaks dir --max-archive-depth 2`.

| Leak | `module-security` | gitleaks |
|---|---|---|
| The project's role token in an HTTP log | **found** | missed — no known shape |
| The same token inside a zipped Playwright-style trace | **found** | missed |
| JWT | found | found |
| `db.password: …` | **found** | missed — low entropy |
| AWS access key | missed | **found** |
| GitHub token | missed | **found** |
| Stripe key | missed | **found** |
| Slack webhook | missed | **found** |

Each found four or five and they overlap on one; together, eight of eight.
The own scan knows what no generic scanner can — this run's actual
credentials — and gitleaks knows hundreds of credential shapes the own scan's
three patterns do not.

**Decision: combine.** Keep the own scan (exact known secrets, archives,
before upload); read a gitleaks report as a second input instead of growing a
pattern catalogue here. Until that reader exists, run gitleaks next to it in
CI. Found on the way and fixed: a finding in `app.properties` was reported as
`/{value}`, because the file-name mask let through extensions of at most 8
letters; it now allows 16 (`.properties`, `.network`), still masking names
with digits or IDs.

## 3. `module-api-explorer` walker vs EvoMaster

From the petclinic field test
([research/quality-dogfood-petclinic.md](research/quality-dogfood-petclinic.md)):

| | Explorer (GET only) | EvoMaster, black box, 3 minutes |
|---|---|---|
| HTTP calls | 26 with the functional tests | 1879 |
| Operations answering 500 | 1 | 41 |
| Operations with a response schema violation | 2 | 36 |
| Tests for the findings | — | 134 JUnit 5 |
| Writes | never, unless two keys are set | always, in black-box mode |
| Same requests every run | yes — artifacts diff | no — a search |
| Roles | access matrix per configured role | not in black-box mode |

**Decision: keep, frozen.** As a defect hunter the walker is a partial wheel
and loses by an order of magnitude; that job belongs to EvoMaster and
Schemathesis, whose results `module-quality` reads (WFC report,
`module-api-fuzz`). What the walker is for has no off-the-shelf equivalent:
a deterministic, safe-by-default pass whose output diffs between runs, the
runtime contract report, the access matrix per role, the contract guard, the
stub contract, replay. Bounds: no new request-generation or search strategies
in the walker — a gap in finding defects is answered by a fuzzer's report, not
by growing it.

## 4. The template engine of the test emitters (#187 E0)

Part 2 of #187 renders tests from `test-model.json` with templates under
`emitters/<target>/`. The toolbox rule asks for an established engine; the
question was which. Decided in December 2026 on what the emitters need, not
on a benchmark: rendering a few dozen files takes milliseconds in any of them.

| | Logic in templates | Ports to other languages | Dependencies | License | In the Boot BOM |
|---|---|---|---|---|---|
| **JMustache 1.16** | none (Mustache) | the same templates render in Python, JS, Go, Rust | one jar, none transitive | BSD | yes |
| mustache.java | none (Mustache) | same as above | one jar | Apache-2.0 | no |
| Handlebars.java | helpers | partly (helpers are per language) | several | Apache-2.0 | no |
| FreeMarker | a language of its own | no | one jar | Apache-2.0 | yes |
| Pebble | Twig-like | no | several | BSD | no |
| jte | Java in templates, precompiled | no | a build plugin for precompiling | Apache-2.0 | no |
| StringTemplate 4 | strict separation | partly (ST ports are uneven) | ANTLR runtime | BSD | no |

**Decision: JMustache.** Mustache keeps every decision — names, escaping,
what a review marker says — in tested Java (`JavaJunitEmitter`, `JavaText`),
and the template is only layout. That matters twice here: an emitter written
later in another language against the schema can render the same templates
with its own Mustache, and a hostile document cannot reach code through
template logic. JMustache is what OpenAPI Generator renders its templates
with, is one jar without transitive dependencies, and its version comes from
the Spring Boot BOM, so it adds no version line to maintain. mustache.java is
the equal alternative and lost only on that last point. The HTML escaper is
switched off (`escapeHTML(false)`): code is not HTML, and every value is
escaped as Java before it reaches a template. Bounds: no helpers or lambdas registered
with the compiler — anything a template would need logic for goes into the
view the emitter builds.

**Client generators per target** (the second half of E0):

| Target | Generator | Compiles on the reference documents |
|---|---|---|
| Java | `module-api-codegen` | yes — `ApiCodegenExampleTest` (`demo-api.yaml`) and the petclinic field test (§1) |
| Python | openapi-python-client 0.30.0 | runs, but does not pass mypy 2.5.0: 12 errors in `client.py` of every client, 7 more in two of them |
| TypeScript | openapi-typescript 7.13.0 (with openapi-fetch 0.17.0) | yes — `tsc --strict` 5.9.3, no errors |
| TypeScript | @hey-api/openapi-ts 0.99.0 | yes — `tsc --strict` 5.9.3, no errors |

Python and TypeScript were measured in December 2026 on 17 OpenAPI 3.0
documents of this repository (67 operations, the console's 20 among them);
3.1 and a large foreign document were not. Every generator produced every
operation. The clients of `lab-shop.yaml` then called a loopback server:

| The API answers | openapi-python-client | openapi-fetch and @hey-api |
|---|---|---|
| as documented, 200 or an error | status and typed body | status and typed body |
| an undocumented status | status, no body parsed | status and body |
| a documented error with an HTML body | `JSONDecodeError`, the status is lost | status and body |
| 200 or 201 without a required field | `KeyError`, the status and the created id are lost | status and body, nothing noticed |
| 200 with wrong types | accepted silently | accepted silently |

**Decision: the generated tests keep the plain HTTP client of their language.**
A draft captures what the chain created before any check can stop it, so the
cleanup still runs, and then checks the status. A client that throws on a
broken answer takes both away exactly when the API is broken, which rules out
openapi-python-client. It also runs on httpx2, Pydantic's continuation of
httpx, so a project would carry two HTTP libraries. The TypeScript clients
keep the answer but replace Playwright's request context, and with it the
trace and the fixture that gives each role its token. No typed client
notices wrong types while the test runs: that stays with the contract guard
over `testforge run`.

**openapi-typescript alongside, by choice of the team.** Its output is types
only, with no runtime code, and fits the request context as it is:
`data: {…} satisfies components["schemas"]["PlaceOrder"]`, and the same type on
the parsed answer. With one request and one response field renamed in the
generated types, `tsc` failed on both lines of the test. It is not added to
the generated project: `TestModelDiff` already reports such a change, and the
types would cost every project one more tool and 1,199 generated lines for a
20-operation document.

The Java target of E1 calls `ApiClient` directly; using the typed clients of
`module-api-codegen` in generated tests is a later step.

## 5. `forge isolation` vs Hadrian

The second trial ([research/trial-02-three-raw-apps.md](research/trial-02-three-raw-apps.md)) found its most
serious defects by hand: a user of one company could modify and delete another company's objects (PCS
`PUT`/`DELETE /vessels/{id}`, `POST /customs/submit/{id}`). No tool in the trial found them — Schemathesis works
as one user, and the read-only access scenario only sends GET. Before writing a two-user *write* check, the
established tool was measured, in the manner of the rows above.

**Tool:** [Hadrian](https://github.com/praetorian-inc/hadrian) 1.0.0 (Praetorian, Apache-2.0, Go). It is the
established open-source tool for exactly this: cross-user BOLA/BFLA on read, write and delete, role permutation,
and a three-phase mutation pattern (create as the victim, attack as the attacker, verify) that proves a break.
Built from source and examined against the PCS stand (OpenAPI 3.1, FastAPI).

| | Hadrian 1.0.0 | what the trial needs |
|---|---|---|
| Spec input | kin-openapi 0.133 rejects OpenAPI 3.1 (`exclusiveMinimum` as a number): all three trial specs fail to load | FastAPI emits 3.1 |
| Object id in a write | shipped REST templates are `simple`: the id is the spec's `example` or `"1"`, so on UUIDs the write hits a non-existent object — the same blindness as Schemathesis | the real id of an object the first user owns |
| Proving a break | the three-phase mutation templates that create-as-victim/attack/verify are hand-authored per endpoint (the crAPI examples) | should hold per run, not per endpoint |
| Roles | hierarchical: a pair is tested only when `attacker.level < victim.level`; same-level pairs are skipped | the defect is two agents of the **same** role, different company |
| Triage | the simple templates lean on an optional LLM to judge a 200 | a deterministic verdict |
| Runtime | Go toolchain | the trial targets are foreign FastAPI apps, no JVM/Go assumed |

**Decision: keep own, narrow.** `forge isolation` is not a BOLA engine and makes no attempt to be one — Hadrian
is that, and a project with a role hierarchy and a 3.0 document should use it. The command does only the one
thing the trial proved valuable and no tool did out of the box: given the two users' tokens and the ids of the
first user's objects, the second user attempts each documented write and the first user reads before and after,
so a change or deletion is proven. It reuses `forge fuzz`'s spec loader and runs without a JDK, next to the
read-only access scenario. Bounds: no id discovery, no body synthesis, no role search — those are a fuzzer's or
Hadrian's job. Measured from source and one real parse attempt; the live attack run was not completed in this
environment, so the id/role findings above are read from Hadrian's code, not reproduced end to end.

## What follows

- ~~A `module-quality` reader for gitleaks' report~~ — done: `static-analysis`
  reads SARIF from gitleaks and the other scanners.
- docs/toolbox.md: the three rows are no longer `own — review`.
