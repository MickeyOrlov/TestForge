# module-security: working on this module

Read root AGENTS.md and README.md first.

Scope: security findings, explicit coverage and gates; passive API response
checks; subsequent opt-in probes and delegated scans.
May depend on core, module-http, module-auth and module-api-explorer. No dependency on module-quality/reporting.

Style: like the rest of the repository — 4-space indentation, explicit imports
(no wildcards), 8-space continuation; google-java-format `--aosp` produces it.

Invariants:
- The artifact scan matches this run's known secrets exactly and opens archives;
  credential *shapes* (cloud keys, vendor tokens) are gitleaks' job — combine,
  do not grow a pattern catalogue here ([docs/toolbox-decisions.md](../docs/toolbox-decisions.md) §2).
- Inert by default. Passive checks add no traffic and never replace a response.
- Never retain observed values in findings, coverage, logs, errors or SARIF.
- Missing/incomplete coverage never passes the gate or resolves old findings.
- Accepted IDs require reasons; baseline promotion is explicit.
- Additional traffic requires explicit configured test targets and bounded work.

Tests: SecurityPassiveTest, SecurityAuthTest, SecurityPassiveExampleTest and
SecurityAuthExampleTest, SecurityTransportTest, SecurityArtifactTest,
SecurityTransportExampleTest and SecurityArtifactExampleTest. Before finishing:
`./gradlew :module-security:test :architecture-tests:test`, then `./gradlew build`.
Update README/examples/CHANGELOG with behavior changes. Keep the module removable.

B4: never weaken global JDK TLS settings or treat a locally-disabled algorithm
as server rejection. testssl.sh: pinned digest, no pull, fixed policy, `--nodns min`,
no `--phone-out`; keep only id/severity/CVE/CWE, never its finding text; an incomplete
scan adds no finding and stays not_measured (a finished run with WARN checks keeps its
findings, those checks and tls-testssl not_measured). SecurityTestsslCli is the
security-audit bridge (stdout = report only, CodingRulesTest exemption); SecurityNucleiCli is the same
for the Nuclei header scan (DockerNucleiEngine takes an absolute Docker CLI path). Tests: SecurityTestsslTest (replays a real
3.2.5 report); run :example-tests:securityTlsTest for engine/container changes. B5: no following symlinks, unbounded reads or secret values
in diagnostics; leaks block upload even when ordinary findings are accepted.

B3: delegate through the loopback read-only gateway, never document servers.
Only reviewed rules and pinned images; startup/timeouts/cleanup failures are
incomplete. Never persist raw console/report evidence or put credentials in
process arguments/plans. Read SecurityActiveTest and SecurityZapIT before edits.
Run :example-tests:securityScanTest for actual scanner/transport changes.
Aggregate reports expose measured and complete separately; an enabled but
unexecuted block cannot be hidden by other measurements. A4 consumes this
contract and remains part of module-quality.

Nuclei: fixed signed upstream header template, SHA-256 and image digest pinned.
Use the anonymous GET-only gateway with literal routes, no queries, redirects,
credentials or response bodies. Keep runtime downloads and Interactsh off.
Preserve the value-free report and fail closed on incomplete coverage. Changes
to the reviewed policy must update its coverage key and review the vendored bytes.
Run :example-tests:securityNucleiTest on the pinned container and rerun ZAP acceptance
when the shared gateway changes.

Business policies: `BusinessSecuritySuite`, `BusinessSecurityPlanner`,
`BusinessSecurityRunner` and private bounded JDK exchange. No automatic permission
or tenant inference. Full document × role × kind scope; no silently omitted cells.
Controls must succeed; writes need subsequent state assertions; cleanup is bounded
and attempted on failure. Keep credentials and runtime bindings out of artifacts.
Tenant aliases and all policy IDs/reasons are explicit non-sensitive metadata.
Update `BusinessSecurityTest`, `BusinessSecurityExampleTest` and its JSON policy.
Changing the business executor does not require ZAP acceptance unless the scanner
or its transport also changed. Preserve the existing module dependency edges.

Scenario drafts: `BusinessScenarioGraph` resolves only local Link metadata;
`BusinessScenarioGenerator` never sends traffic, obtains credentials, enables
probes or records coverage. Drafts retain empty expected statuses/assertions until
project review. Never copy source examples/defaults, literal Link bodies, remote
references or credentials into artifacts. Preserve ambiguity/cycle/budget refusal
and the non-executable blocked-file behavior. Tests: BusinessScenarioGeneratorTest,
BusinessScenarioGenerationExampleTest and the published business-security smoke.
Setup controls may create collection resources; final verification binds to the
primary fixture or last write probe, never an unrelated object.

Policy validity: BusinessPolicyRunner/Preflight/ContractSnapshotter. Inspection is
metadata-only; only writeReview changes review files. Default required=false.
Never persist/hash actual literals/observations; document structural comparison
limits. Required guard + business execution must both be observed. Preflight
failure must precede HTTP and produce incomplete coverage, never a finding that
can be baseline-accepted. Keep dependency-level impact and explicit file promotion.
Tests: BusinessPolicyTest, BusinessPolicyValidityExampleTest, published consumer.

Business invariants/paging: typed BusinessInvariant AST, exact bounded evaluator
and BusinessResponseReader. No scripts, implicit numeric coercion or cursor URL
navigation. Controls require meaningful response-backed membership; probes cannot
use constant-only invariants. Aggregation and evaluation must remain bounded;
partial list evidence is incomplete, observed violations remain findings. Rule
resolution requires exact step/phase/actor coverage, never parent-case coverage.
Preserve old Step constructors/JSON and empty-feature review shapes. Tests:
BusinessInvariantTest, BusinessPaginationTest, BusinessEffectsExampleTest and
published business-security consumer. No source/dependency edge changes needed.

Idempotency: optional BusinessIdempotency metadata uses only two explicit header
names and earlier case-local string bindings. Never broaden to arbitrary headers
or inherit global HTTP retries/headers. Credential placement conflicts must fail
before any HTTP/token fetch. REPLAY identity includes header and binding alias;
keys cannot enter structural snapshots, findings, URIs or hashes. Preserve both
old Step constructors and absent-feature snapshot shapes. Policy preflight must
check header declaration and binding availability. Tests: BusinessIdempotencyTest,
BusinessIdempotencyExampleTest and published consumer. Sequential results never
claim concurrent-race, key-expiry or durable-delivery coverage.

`SecurityZapCli` is the process bridge module-security-audit's ZAP engine starts: stdin job,
stdout security v1 report only, exempt from the standard-stream rule by name. It reuses
SecurityActiveRunner unchanged; never give it options of its own or a second scan path.
