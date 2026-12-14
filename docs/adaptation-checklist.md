# Adaptation checklist

One pass from cloned template to a project-ready framework. Works for humans
and agents alike; the detailed playbook lives in [AGENTS.md](../AGENTS.md).

## 1. Identity

- [ ] Rename group `io.testforge` and packages to the target namespace
- [ ] `rootProject.name` in settings.gradle
- [ ] Review LICENSE/NOTICE ownership

## 2. Environments

- [ ] Copy `application-staging.example.yml` → `application-<env>.yml` per
      environment; fill endpoints, keep secrets in env vars / secret manager
- [ ] Verify `-DtestEnv=<env>` selects the profile (forwarded by the root
      build.gradle into forked test JVMs)
- [ ] CI: one job per environment (see `.gitlab-ci.yml` / `.github/workflows`)

## 3. Modules

- [ ] For an independent project use [recipes](../tools/recipes/README.md).
      A source fork removing modules must also update dependent examples,
      build references, recipe cards and architecture rules.
- [ ] **module-mock**: find the request field that ties a downstream call to
      one scenario; point `forge.mock.scope-json-path` at it. Without it
      parallel runs WILL fight over shared stubs
- [ ] **module-http**: `forge.http.base-url` per environment (plus
      `services.<id>` for several backends); extend
      `forge.http.logging.redact-*` with this product's credential field names
      BEFORE the first CI run uploads a log; add authentication as an
      `ApiRequestCustomizer`. Leave `scope.json-path` unset — it follows
      `forge.mock.scope-json-path`
- [ ] **module-auth**: one `forge.auth.roles.<role>` per test persona,
      secrets from env vars; `@AsUser("<role>")` instead of login calls in
      tests. Prefer `local-jwt` where the system under test accepts a shared
      secret, so CI needs no identity provider
- [ ] **module-api-explorer**: same `forge.api-discovery.specs` registry plus
      `forge.http.base-url`; keep `methods` at the GET/HEAD/OPTIONS default and
      never enable `allow-unsafe-methods` against a shared environment. Run it
      from an environment profile job, not the default build
- [ ] **module-db**: add entities + repositories for asserted tables; one
      `SchemaValidator` test per entity in a scheduled CI job. If the product
      publishes client/DTO artifacts — depend on them, never duplicate
- [ ] **module-db-contract**: set `forge.db-contract.schema`, exclude migration
      bookkeeping tables, capture a baseline with `writeBaseline()`, and run
      `assertCompatible()` from a scheduled or review job
- [ ] **module-contract**: encode external payloads as `MessageContract`
      (quick field checks) or `SchemaContract` resources (full JSON Schema)
- [ ] **module-kafka**: list topics, enable only in broker-reachable profiles
- [ ] **module-quality**: a CI step after the test jobs running `assertAcceptable()`; read the first `quality.md` before tightening the gate
- [ ] **module-gherkin** (optional): only with feature files — one suite class, glue per module used; otherwise delete it
- [ ] **module-rabbitmq**: list exchanges in `forge.rabbitmq.bindings`, enable only in broker-reachable profiles; delete the broker module the product does not use
- [ ] **module-data**: implement `PreparedDataProvider<T>` per expensive
      domain state (drive the product API — typically a module-flow run);
      preload hot variants in a suite hook
- [ ] **module-web**: 2–4 heaviest pages into `forge.prewarm.urls` (CI profile)

## 4. Tests

- [ ] Wire `ScenarioContextExtension` on test base classes that use
      `ScenarioContext` (worker threads are reused — leftovers leak)
- [ ] Unique data per run only (`RunUniqueValues` + `Generators`), no shared
      mutable fixtures
- [ ] Side-effect assertions via `StateSnapshot`/`StateDiff` where a plain
      "row exists" check would hide duplicates or neighbour damage

## 5. Hygiene before the first push

- [ ] `./gradlew build --rerun-tasks` green
- [ ] No secrets in git (grep for passwords/tokens/keys)
- [ ] No previous-employer domain terms in `src/`
- [ ] `example-tests/README.md` table lists every example test
