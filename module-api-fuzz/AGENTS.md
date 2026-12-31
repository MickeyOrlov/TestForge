# module-api-fuzz: working on this module

Read the root [AGENTS.md](../AGENTS.md) first. This file is about *changing*
`module-api-fuzz`; how to *use* it lives in [README.md](README.md).

**Scope:** Thin adapter over the Schemathesis CLI: config, safety policy, command, process, NDJSON ingestion, evidence.

**May depend on:** `module-api-discovery`.

## Invariants (do not break)

- TestForge contains no fuzz engine. Generation, shrinking, stateful testing
  belong to Schemathesis.
- `--include-method` alone is not enough; the generated `schemathesis.toml`
  enforces the method policy too. Change both together.
- Execution/config errors always fail `assertHealthy()`; findings fail only with
  `fail-on-findings=true`.
- URLs in evidence and in `report.md` go through `UrlRedactor`, which masks
  every query value, not a list of known-secret names.
- Only a report the current run wrote is parsed: the directory is
  snapshotted before the process starts.
- `NdjsonRedactor` runs right after the process and before anything reads or registers the NDJSON
  report: Schemathesis writes real header values there even with `--output-sanitize true`.
- `tools/recipes/fuzz.py` is the same adapter without a JDK. A change to the pinned release or to the
  method policy goes into both.
- `report.md` holds check names, operation labels, a message's first line and
  TestForge's own arguments — never request headers or bodies. `findings.json`
  holds the same groups without messages; `module-quality` reads its
  `groups[specId, key, accepted]` and `outcome`.

`ApiFuzzAuditCli` is the security-audit bridge: stdin job, stdout security v1 report only
(CodingRulesTest exemption). It runs `ApiFuzzRunner` unchanged, safe methods only, requires the
exact release, reports per-operation coverage from `ScenarioFinished` labels and low findings
without messages. `ApiFuzzAuditCliTest` covers it.

## Tests

Own: 13 tests incl. `FuzzSafetyPolicyTest`, `SchemathesisCommandTest`, `NdjsonReportParserTest`; `RealSchemathesis*` need the CLI installed. Example: `ApiFuzzExampleTest`.

## Before you finish

- `./gradlew :module-api-fuzz:test :architecture-tests:test` is green, then `./gradlew build`.
- Public behaviour changed → update [README.md](README.md) and the example test
  in the same commit (`example-tests` is the living documentation).
- New dependency on another module → it must be listed in
  `architecture-tests/.../Modules.java` `ALLOWED_DEPENDENCIES`, and it must be
  a real need, not a convenience.
