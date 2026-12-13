# module-security-audit: working on this module

Read root AGENTS.md and README.md first. Design and ordered acceptance:
[security-audit-roadmap.md](../docs/security-audit-roadmap.md).

Scope now: private profile, pure declaration planner, bounded import of existing
security-v1 assessments, explicit reports and trusted private-I/O process/CLI
foundation. Dependencies: core only. No mandatory module-security, module-quality,
module-reporting, scanner libraries or Docker dependencies. Existing engine
integrations must be reused through an explicit optional seam in later work.

Invariants:
- Inert by default. Planning never performs DNS, filesystem inspection, token
  fetches, process launch or HTTP; declaring a path is not checking that file.
- PLANNED/runnable is not measured security coverage; plans have executed=false.
- Include every asset x engine cell with fixed reasons, even disabled/unsupported.
- Never serialize a private profile into an artifact. Locations, credentials,
  ports and local paths must not enter plans, errors or toString. Aliases are
  explicitly non-sensitive metadata; do not invent identifiers from target data.
- No arbitrary shell command, implicit host discovery or unpinned enabled engine.
  No credential material in config: references only. Network/engine-specific
  runtime guarantees remain later work; do not imply syntax validation establishes reachability or confinement.
- Parse bounded strict JSON without leaking parser input or exception causes.
- Keep the module removable and explicit dependency edges. Use explicit imports
  and 4-space indentation; no Thread.sleep or production standard streams.

Before finishing: :module-security-audit:test, :architecture-tests:test and full
build offline; update example/README/CHANGELOG and stage status. Published-JAR
consumer complements source examples. New engine adapters need pinned actual
versions, broken/fixed owned fixtures, sanitized output and timeout/cleanup tests;
mocked execution alone is not acceptance of a real scanner integration.

Stage 2 adds SecurityAuditImports/Runner/Report and a versioned JSON envelope over
existing security v1. Keep the file-contract bridge and core-only dependencies;
no duplicate baseline, severity policy or automatic acceptance. Native checks are
engine TESTFORGE, never mislabeled ZAP. Require explicit injective target aliases;
withhold source role/free-text evidence/reasons. Preserve valid partial findings;
malformed evidence is incomplete, not trusted findings. Input and aggregate/output
bounds fail closed. Public JsonNode accessors return copies. Reports are mode
IMPORTED, not an attestation of execution/freshness or full API coverage. Register
only the new private invocation directory's files. No symlink ancestors; no raw
source diagnostics/cause strings. Update security-audit.schema.json with contract
changes and verify it against actual serialized reports. Tests: ResultsTest,
ResultsExampleTest and published standalone consumer. Scanner execution is still
stage 3+, not a consequence of report aggregation.

Stage 4: ZapAuditAdapter reuses module-security's reviewed scan through the process
bridge io.testforge.security.SecurityZapCli (stdin job, stdout security v1), never a
compile dependency or a second ZAP integration. Operation aliases are explicit trusted
configuration; the fixed rows outside-scope and scan-run are the only implicit ones.
A credentialed asset is scanned only with an adapter-configured
SecurityAuditCredentials.Placement, else refused; the value goes in the stdin job and only
module-security's gateway sends it (never the scanner, report or ledger). Acceptance is
SecurityAuditZapIT on the real pinned image (securityScanTest); ZapAuditAdapterTest is
preparation only.

Stage 5: TrivyAuditAdapter starts TrivyAuditBridge (this module; stdin job, stdout
security v1) which runs the project's pinned Trivy (the :licenseScan digest) with no
network, read-only root and database, never pulling an image. Stale database, end of
life distribution, absent image, failed scan or foreign version stay not_measured.
Findings use the single target artifact; paths and secret text never reach the report.
Acceptance is SecurityAuditTrivyIT (trivyTest, tag trivy); TrivyAuditBridgeTest runs
recorded output through the real importer.

Stage 6a: TestsslAuditAdapter starts module-security's SecurityTestsslCli (its pinned
testssl.sh image and fixed policy) for NETWORK https URLs reduced to https://host:port.
Single target alias endpoint; check names lower-cased by the CLI. Unexplained failures
stay not_measured; WARN checks of a finished run are not_measured but findings stay.
Acceptance is SecurityAuditTestsslIT (securityTlsTest, tag testssl, one JVM per class).

Stage 6b: NmapAuditAdapter starts NmapAuditBridge (this module) for NETWORK HOST assets
with explicit ports and a literal IP (DNS names refused). Native pinned Nmap, unprivileged
connect scan only: no discovery, DNS, -sV, -O or NSE. Single target alias host; one coverage
row per port; open ports are info if declared exposed by the adapter, else medium. All ports
filtered = host not shown reached = every port not_measured; a declared exposed port that is not
open = not_measured (stage 9 pilot defect: an unreachable host read as clean). Version
mismatch, failed run or XML not matching the requested scan leaves every port not_measured.
Acceptance is SecurityAuditNmapIT (nmapTest, tag nmap); NmapAuditBridgeTest runs recorded XML.

Stage 7a: NucleiAuditAdapter starts module-security's SecurityNucleiCli for SERVICES URL
assets (origin + optional literal base path); pages and their aliases are adapter config.
Only the pinned image and its single hash-checked header template run, through the scoped
GET gateway; no broad template set. Coverage per page, info findings aliased
<page>-<matcher> (page alias <= 29 chars; MATCHERS mirrors module-security's list).
Credentials follow the stage 4 rule (Placement, gateway-only).
Acceptance is SecurityAuditNucleiIT (securityNucleiTest, tag nuclei).

Stage 7b: SchemathesisAuditAdapter starts module-api-fuzz's ApiFuzzAuditCli for APPLICATION
URL assets with a local OpenAPI; read-only operation aliases, examples, seed and the CLI path
are adapter config. Exact release required; coverage per operation from finished scenarios;
low findings schemathesis-<check>, no messages. Acceptance is SecurityAuditSchemathesisIT
(schemathesisAuditTest, tag schemathesis).

Stage 8a: SecurityAuditHistory (ledger file; key = sha256 of asset/engine/check/target,
first 32 hex; only a MEASURED job resolves; confidence/exposure never derived from severity)
and SecurityAuditGate (fail-on severities; acceptances need reason + expiry <= 1 year; expired
and stale listed; incomplete jobs fail). CLI run --history [--triage]. No database or UI.

Stage 8b: SecurityAuditDefectDojo writes the ledger as DefectDojo Generic Findings Import JSON
(CLI export --history [--triage]; runs nothing; missing history = exit 3). unique_id_from_tool =
ledger key; resolved = is_mitigated; current acceptance = risk_accepted + mitigation text. Title and
description hold identity only (DefectDojo's default reimport hashes them; anything volatile there
duplicates findings — verified on 3.6.1). Reimport never lifts risk acceptance. Emit only parser-known
keys (unknown keys fail the import), booleans as JSON booleans, aliases only, no hosts/evidence.
TestForge never uploads; the ledger stays the source of truth.

Stage 3: SecurityAuditExecutor/Adapter/Command and SecurityAuditCli. Additional
execution opt-in; no bundled engines or adapter discovery from profile/CLI.
Trusted adapter preparation is bounded/interruptible and may not launch anything.
Only executor launches structured canonical binaries, with private cwd, cleared
env, stdin credentials, combined output bound and overall monotonic deadline.
Never persist raw stdout/stderr, argv, PIDs, credentials or private context.
Success exit codes are adapter-reviewed; findings exits are not automatically
crashes. Cancellation/timeout/late preparation/failed cleanup stay incomplete.
Jobs are sequential; concurrency ceiling is not a promise of parallel work.
No OS/network sandbox claim: PRIVATE_IO_NO_OS_SANDBOX. Only observed descendants
can be tracked; real adapters still need proven gateway/container scope, DNS,
request/egress/mutation controls. Keep escaping/unobserved-process limitations
visible. Receipt schema refers to the existing audit schema; no new baseline or
severity policy. Tests: ExecutorTest, CliTest, ExecutionExampleTest, published CLI.
