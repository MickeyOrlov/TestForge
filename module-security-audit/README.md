# module-security-audit

An opt-in internal aggregator foundation. Current capability: **profile planning and import/aggregation of existing
normalized security assessments, an explicit trusted process/CLI foundation, and six real engines: ZAP for the
application layer (stage 4), Trivy for service images and repositories (stage 5), testssl.sh for network
HTTPS endpoints (stage 6a), Nmap for explicit TCP ports on network hosts (stage 6b), Nuclei's reviewed
header policy for service pages (stage 7a) and Schemathesis fuzzing of read-only API operations (stage 7b)**. Planning installs and launches nothing and accesses no target, DNS or local input file;
only an explicit run with a registered adapter does. A runnable plan is not a security verdict.
Full staged design: [security-audit-roadmap.md](../docs/security-audit-roadmap.md).

```yaml
forge:
  security-audit:
    enabled: true
    max-assets: 100
    max-jobs: 700
    max-requests: 1000
    timeout-seconds: 1200
    max-concurrent: 2
```

`SecurityAuditPlanner` is auto-configured; planning refuses the default disabled
configuration. Calling `plan` is explicit; enabling it triggers no work at startup.
Only core is a module dependency. No scanner library, Docker or hosted service
is required to consume this first stage.

## JSON system profile

```json
{
  "id": "shop",
  "environment": "TEST",
  "allowedHosts": ["api.internal", "registry.internal", "db.internal"],
  "assets": [
    {"id":"api","layer":"APPLICATION","kind":"URL",
     "location":"https://api.internal","openApi":"/private/specs/shop.json",
     "credentialRef":"customer"},
    {"id":"image","layer":"SERVICES","kind":"IMAGE",
     "location":"registry.internal/shop@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
    {"id":"database","layer":"NETWORK","kind":"HOST",
     "location":"db.internal","ports":[5432]},
    {"id":"tls","layer":"NETWORK","kind":"URL",
     "location":"https://api.internal"}
  ],
  "engines": [
    {"engine":"ZAP","enabled":true,"version":"2.16.1"},
    {"engine":"TRIVY","enabled":true,"version":"0.58.0"},
    {"engine":"NMAP","enabled":true,"version":"7.95"},
    {"engine":"TESTSSL","enabled":true,"version":"3.2.0"}
  ],
  "budget":{"maxRequests":500,"timeoutSeconds":600,"maxConcurrent":2}
}
```

Versions above illustrate syntax only, not recommended/current releases. Actual
engine installation, artifact provenance, vulnerability databases and rulesets
are not checked at this stage. Image references require explicit unambiguous
registry and sha256 digest. Repository/OpenAPI paths must be absolute normalized
local paths, but existence, symlinks and content are checked only by later stages.
No production environment, subnet discovery or arbitrary command syntax exists.

```java
SecurityAuditProfile profile = SecurityAuditProfiles.parse(json);
SecurityAuditPlan plan = planner.plan(profile);
```

The parser accepts at most 262144 characters, depth 32, string length 4096 and
number length 10. It rejects unknown/duplicate JSON fields, trailing content,
scalar coercion, null primitive values, invalid enum values and duplicate asset
or engine declarations with fixed diagnostics and no raw parser exception cause.
Profiles and assets redact toString. Locations must never be printed or copied
into reports. Raw credential fields are not part of the schema; credentialRef is
only a structural alias for a later resolver.

## Visible matrix and limits

All assets x all seven known engines appear, sorted by asset alias and stable enum
order. A missing engine declaration is disabled, never silently omitted.

| Job state | Meaning |
|---|---|
| PLANNED | Compatible enabled engine, required declaration metadata supplied |
| BLOCKED | Enabled applicable engine lacks allowed host, OpenAPI declaration, explicit ports or HTTPS |
| DISABLED | Compatible engine was not explicitly enabled |
| NOT_APPLICABLE | Engine does not support this asset's layer/type |

The plan is runnable only with at least one PLANNED job and no BLOCKED jobs.
`executed` is always false from this planner. It contains aliases, layer/type,
engine versions, status/fixed reason and requested bounds; no locations, ports,
local paths, credential references, payloads, secrets or executable commands.
It is not a security report and cannot be used as measured coverage or a gate.

Defaults/hard caps: 100/1000 assets, 700/7000 matrix jobs, 1000/10000 requests,
1200/3600 seconds, 2/8 concurrent jobs. Profile budget defaults to 1000 requests,
600 seconds and 2 jobs and must fit administrative ceilings. Each host can
specify at most 100 distinct ports (1..65535); only HOST accepts port lists.
URL/host/image registry names require an exact declared host allowlist for a job
to be PLANNED. URL credentials, query/fragment data, wildcard/CIDR hosts, encoded
paths and unnormalized traversal paths are refused. Network/URL ports are target
declarations, not permission to scan additional hosts or ports.

Runtime DNS/egress/redirect checks, credential resolution, file validation,
process isolation, raw scanner normalization and scanning are future
stages, not implied by successful declaration planning. No security completeness
claim is made. See SecurityAuditPlanningExampleTest and the independent published
JAR consumer for executable usage.

## Stage 2: reuse existing security assessments

`SecurityAuditImports.securityReport(asset, version, bytes, targetAliases)` accepts
**module-security's existing `security-findings.json` formatVersion 1**. It assigns
engine TESTFORGE, not ZAP. Other adapters can submit already-normalized v1 data
through `normalizedReport`. The importer never parses raw scanner output: an adapter's own
process normalizes it first (stage 5's `TrivyAuditBridge` does that for Trivy).
There is no dependency on module-security/http/auth: this is a file-contract bridge.

```java
var evidence = imports.securityReport("api", "1.3.0-SNAPSHOT", upstreamBytes,
    Map.of("GET /protected", "protected-resource"));
var report = auditRunner.run(plan, List.of(evidence));
```

Enable TESTFORGE explicitly on an APPLICATION URL asset to import the native
checks. It does not require an OpenAPI declaration for already-produced evidence.
It adds a seventh engine to the visible matrix. Default/hard job ceilings are now
700/7000; other stage-1 bounds remain unchanged.

The importer validates the v1 shape, exact field sets, enums, count/coverage
consistency, bounds and finding identity. It projects the existing finding and
coverage shapes rather than introducing another security model. Every source
target in findings **and coverage** needs an explicitly supplied non-sensitive
alias; different targets cannot share one alias. This prevents source addresses,
object IDs or paths from entering audit artifacts. Role values and free-text
source evidence/acceptance/coverage reasons are withheld and replaced with null
or fixed descriptions. Consult the restricted upstream report for full existing
proof and acceptance reasons. Rule IDs and engine/version/target aliases remain
trusted non-sensitive metadata; this is not a universal secret detector for
arbitrary content disguised as normalized metadata.

Input is bounded strict JSON (no duplicate/unknown fields, trailing data, excessive
depth/strings/entries). Invalid, oversized or unmapped data returns incomplete
import evidence with a fixed diagnostic. No raw input or parser cause is retained.
Valid partial upstream reports retain their findings while remaining incomplete.
Malformed reports are not accepted as finding evidence.

`SecurityAuditRunner.assess(plan, evidence)` is pure aggregation.
`run(plan, evidence)` additionally writes JSON/Markdown in a fresh private
`results.output-dir/audit-*/` directory and registers both through ArtifactSink.
Only the current invocation's files are registered. Output-directory ancestors
must be canonical/non-symlink paths (on macOS, resolve temporary paths with
`toRealPath` before configuring them). Configuration:

```yaml
forge:
  security-audit:
    enabled: true
    results:
      output-dir: build/security-audit
      max-bytes: 2097152  # per input/report file, and total projected evidence
      max-entries: 10000  # combined findings + coverage across imported sources
```

The envelope has formatVersion 1 and mode IMPORTED. Its jobs retain layer, asset,
requested/evidence engine versions and the projected security report v1. JSON
Schema is packaged as `/security-audit.schema.json`. No scanner has been launched
by this stage. Importing a report does not independently attest its origin,
freshness, authentication or full system scope; the caller/adapter must supply
matching current evidence. Later execution must enforce those prerequisites.

A planned job without one matching source, an invalid/partial source or version
mismatch is INCOMPLETE. Duplicates cannot establish completion. Evidence for
unplanned/disabled jobs is a configuration error; missing plan cells and aggregate
bounds fail closed. Existing findings are retained on valid partial/version-
mismatched evidence. Blocked jobs prevent completion; disabled/inapplicable jobs
remain visible. With no measured evidence the report is never complete/healthy.

Healthy is the conjunction of all completed upstream verdicts and aggregate
completeness, not a second severity policy. New/accepted/resolved and newCounts
reuse upstream semantics. Baseline comparison/promotion and severity thresholds
remain in SecurityRunner; the audit runner exposes no baseline promotion or
independent assertAcceptable method. An accepted artifact-secret finding cannot
produce a healthy import. No cross-engine deduplication or implicit acceptance.

Tests: SecurityAuditResultsTest; SecurityAuditResultsExampleTest imports an actual
SecurityRunner report before/after its explicit writeBaseline and verifies the
baseline file is unchanged by the audit. The published consumer's
`securityAuditStandaloneTest` uses only audit/core JARs plus the test framework and
verifies the original security/http classes are absent.

## Stage 3: explicit process execution and CLI

`SecurityAuditExecutor` is separate from the pure planner and report importer.
It is inert until **both** `forge.security-audit.enabled=true` and
`forge.security-audit.execution.enabled=true`. Supply trusted `SecurityAuditAdapter`
beans explicitly (one per engine) and, when needed, a
`SecurityAuditExecutionContext.Secrets` bean. No scanner adapters or service-loader
plugins are bundled in this stage. Profile/CLI data cannot specify executables,
shell commands, environment variables or adapter classes.

```yaml
forge:
  security-audit:
    enabled: true
    execution:
      enabled: true
      work-dir: build/security-audit-work
      max-output-bytes: 2097152
      cleanup-seconds: 3
      max-children: 32
```

`executor.run(profile)` replans the entire scope, checks enabled assets' declared
local input roots/files and refuses blocked prerequisites before preparation or
credential resolution. An absent adapter or registered-version mismatch is
explicit incomplete evidence. Adapter version is trusted registration metadata,
not independent binary-version verification; each real adapter must prove its
actual pinned scanner version in its acceptance stage.

An adapter's `prepare(context)` must be bounded, interruptible and side-effect
free: it constructs a private `SecurityAuditCommand` with canonical executable,
structured arguments, bounded stdin and explicit source-target aliases. The
executor alone launches it. Argument count/length, stdin, normalized report and
combined stdout+stderr are bounded. Successful exit codes default to `{0}`; an
adapter can explicitly accept finding-bearing codes such as `{0,2}`. A nonzero
exit not in that reviewed policy is incomplete, not a clean result.

Each process receives a fresh private working directory, HOME/TMPDIR there, and
only fixed LANG/LC_ALL environment values. The runtime/OS may inject its own
platform metadata (e.g. macOS text encoding); the parent environment, token env
vars, HTTP defaults and logging filters are not inherited. Credentials are
resolved just before preparation, passed via context/stdin and cleared on close;
adapters must clear any temporary credential copies they create. Known exact or
JSON-escaped credentials in stdout, and exact credentials in executable/argv or
target aliases, block import. Stderr is counted and discarded, never persisted.
This is not a detector for every encoded/derived representation of a secret.

The profile timeout is shared across all jobs, including preparation/startup.
Cancellation is polled during preparation and process execution. Caller interrupt
status is restored after cleanup/reporting. Cleanup grace is additional to scan
time; it is bounded per cleanup step. Later jobs cannot start once cancelled or
out of budget. Jobs currently run **sequentially**: actual concurrency is one,
within the declared ceiling; parallel scheduling is deferred.

Observed descendants are terminated before the parent where possible, with
bounded graceful/forced shutdown and I/O completion. Failed or uncooperative
preparation/cleanup is explicit CLEANUP_FAILED; late returned command input is
cleared and never launched. Owned workspace deletion does not follow symlinks
and is bounded to depth 32 / 10000 entries. Uncertain workspaces are retained
privately rather than counted as cleaned. Configured work/output roots must have
canonical non-symlink ancestors. Input file checks reject symlinks and oversized
OpenAPI files (4 MiB); repository root checks do not establish safety of every
file a future tool might read.

**Boundary:** `PRIVATE_IO_NO_OS_SANDBOX` is not a container, network firewall,
filesystem jail, CPU/disk quota or process-group guarantee. ProcessHandle tracking
cannot guarantee capture of escaped/reparented/unobserved children; observed-child
limits are monitoring limits, not fork prevention. Arbitrary adapter Java code
is trusted code, not sandboxed. Network/DNS pinning, redirects, external scanner
egress, mutation rules and per-request budgets are **not enforced by this generic
process boundary**. Actual scanner adapters must implement/prove those controls
(e.g. reviewed gateway/container) before use; no real scanner is bundled here.

The executor reuses the stage-2 assessment/report and adds a separate
`security-audit-execution.json` receipt (schema
`/security-audit-execution.schema.json`, referencing the existing assessment
schema). Receipt fields are fixed outcomes, started/exit/time/byte metadata and
cleanupComplete; no PID, argv, environment values, locations, stdin or raw console
output is exported. `cleanupComplete` covers observed processes, preparation and
owned workspace cleanup, not containment of unknown escaping descendants.

### File-output command

```bash
./gradlew :module-security-audit:securityAudit \
  -PauditCommand=plan -PauditProfile=/absolute/profile.json \
  -PauditOutput=/absolute/private-output

./gradlew :module-security-audit:securityAudit \
  -PauditCommand=run -PauditRun=true -PauditProfile=/absolute/profile.json \
  -PauditOutput=/absolute/private-output
```

Library CLI entry point:
`SecurityAuditCli plan|run --profile /absolute/profile.json --output /absolute/output`.
Run additionally needs `--enable-run`. Profiles are read through a bounded
non-symlink file channel, strict UTF-8/JSON; unknown/duplicate options are refused.
The CLI writes files rather than printing private diagnostics. Exit codes:
0 = plan written or complete healthy assessment; 2 = complete unhealthy
assessment; 3 = incomplete/configuration/I/O failure. A valid blocked plan can be
written with exit 0; inspect runnable/status fields. **Default CLI registry is
empty: run produces ADAPTER_MISSING/incomplete, not a pretend scan.** Trusted
applications register adapters through Java/Spring; CLI/profile cannot do so.

Examples/tests: SecurityAuditExecutionExampleTest uses an owned Java subprocess,
SecurityAuditExecutorTest exercises timeout/cancel/children/floods/secrets/late
preparation, and SecurityAuditCliTest checks dry run and exit semantics. The
published standalone consumer exercises CLI without security/http modules.
Real ZAP acceptance is stage 4, below.

The portable process layer also does not stop daemon-managed resources such as
Docker containers simply by killing a CLI. A real adapter must prove cleanup of
its external resources; that lifecycle is part of scanner-specific acceptance.
Gradle JavaExec reports a failed task for child exit 2/3; exact 0/2/3 codes apply
to the Java CLI entry point, while Gradle itself uses its standard failure code.

## Stage 4: ZAP for the application layer

`ZapAuditAdapter` is the first real engine. It does not drive ZAP itself: it starts
module-security's reviewed active scan as a process (`io.testforge.security.SecurityZapCli`)
on the application's own classpath. The scoped read-only gateway, the digest-pinned
`zaproxy/zap-stable` image (ZAP **2.17.0**), the reviewed rules (CRLF 40003, reflected XSS
40012, plus ZAP's passive checks) and the redaction stay the ones module-security proves;
that process prints a security v1 report, which the executor imports under engine `ZAP`.
This module still compiles against `core` only; the application that registers the
adapter must have module-security on its classpath.

```java
@Bean
SecurityAuditAdapter zap() {
    return new ZapAuditAdapter(
            Path.of(System.getProperty("java.home"), "bin", "java"),
            applicationClasspath,                   // absolute entries, module-security among them
            Path.of("/usr/local/bin/docker"),       // the executor clears PATH
            "2.17.0",                               // = the profile's ZAP engine version
            Map.of("GET /search", "search", "GET /owners/{id}", "owner-read"),
            300, 10, 240);                          // requests, requests/s, seconds per asset
}
```

```json
{"assets":[{"id":"api","layer":"APPLICATION","kind":"URL",
            "location":"http://127.0.0.1:8080","openApi":"/absolute/openapi.json"}],
 "engines":[{"engine":"ZAP","enabled":true,"version":"2.17.0"}]}
```

- **Every scanned operation needs an explicit alias** (`"GET /path" -> alias`): aliases are
  trusted configuration, never derived from target data. Two fixed rows are mapped for you:
  requests the gateway kept out of scope (`outside-scope`) and a scan that did not complete
  as a whole (`scan-run`). An unmapped target makes the job INVALID_OUTPUT, not a pass.
- **Read-only.** Only GET/HEAD/OPTIONS operations are scanned; others are dropped before
  ZAP sees the document, and the gateway refuses writes.
- **Not clean unless measured.** An operation that never answered successfully (404, 401,
  5xx) is `not_measured`, so the job is INCOMPLETE. A locked API — every request 401 —
  produces no findings and no measured coverage: INCOMPLETE, never healthy.
- **Credentials only with a configured placement.** An asset with `credentialRef` is scanned
  signed in when the adapter has a `SecurityAuditCredentials.Placement`, and refused
  (ADAPTER_FAILED) otherwise rather than scanned anonymously. See "Authenticated scans" below.
- **Docker.** The image must already be pulled (`--pull=never`); the process runs with a
  cleared environment, so the Docker CLI is an absolute path and the daemon is the default
  socket. Each scan's container is removed unconditionally; the run reserves 60 s of the
  overall budget for that cleanup.

Acceptance against the real pinned image, three owned loopback APIs (one reflects a query
parameter into HTML, one escapes it, one answers 401 to everything) and an operation that
never answers: `./gradlew :example-tests:securityScanTest` (`SecurityAuditZapIT`, tag
`containers`, about 40 s once the image is present). The broken API reports `zap-40012` on
`search`, the fixed one does not, every job is INCOMPLETE because of the unanswered operation
or the lock, and the scan never sends a write. A second scenario signs in to a guarded API with a
Bearer token: MEASURED with the defect found, while the same API scanned anonymously stays
INCOMPLETE. Offline: `ZapAuditAdapterTest` (preparation) and module-security's `SecurityZapCliTest`
(the bridge).

## Stage 5: Trivy for service images and repositories

`TrivyAuditAdapter` scans SERVICES assets of kind `REPOSITORY` (a local directory: vulnerable
dependencies, misconfigurations, secrets) and `IMAGE` (a registry reference with a digest:
vulnerable packages and secrets). It starts `TrivyAuditBridge`, a process of this module, which
runs the pinned Trivy image once and prints a security v1 report; the executor imports it under
engine `TRIVY`. The pin is the one the root `:licenseScan` already uses: Trivy **0.76.1**,
`ghcr.io/aquasecurity/trivy@sha256:790fd66d…`.

```java
@Bean
SecurityAuditAdapter trivy() {
    return new TrivyAuditAdapter(
            Path.of(System.getProperty("java.home"), "bin", "java"),
            applicationClasspath,                   // absolute entries, module-security-audit among them
            Path.of("/usr/local/bin/docker"),       // the executor clears PATH
            "ghcr.io/aquasecurity/trivy@sha256:790fd66d1697395d8693d1acaa1ea702406a20f109b6fc7bac8db623eca6c06c",
            "0.76.1",                               // = the profile's TRIVY version and Trivy's own report
            Path.of("/var/cache/trivy"),            // holds db/trivy.db, filled beforehand
            72,                                     // the database may be at most this many hours old
            Set.of("critical", "high"),             // severities that make the result unhealthy
            240);                                   // seconds per asset
}
```

```json
{"allowedHosts":["docker.io"],
 "assets":[{"id":"orders-repo","layer":"SERVICES","kind":"REPOSITORY","location":"/abs/orders"},
           {"id":"orders-image","layer":"SERVICES","kind":"IMAGE",
            "location":"docker.io/acme/orders@sha256:<64 hex>"}],
 "engines":[{"engine":"TRIVY","enabled":true,"version":"0.76.1"}]}
```

- **Offline by construction.** Trivy runs with `--network none`, a read-only root, no
  capabilities, user 65534 and `--skip-db-update`: it cannot fetch a database, a check bundle
  or an image. The database directory is mounted read-only; fill it outside the audit with
  `trivy image --download-db-only` (about 2 GB on disk).
- **Never pulls.** An image is scanned only if the local Docker daemon already holds it under
  that digest (`docker save` into the job's private directory, then `--input`). An image that
  is not there is `not_measured`, not pulled and not passed.
- **Not clean unless measured.** A missing database or one older than the limit, an
  end-of-life distribution (Trivy's advisories for it are no longer complete), a failed or
  timed-out scan, a Trivy release other than the pin, or more than 5000 findings leave the
  scanner `not_measured` and the job INCOMPLETE. A repository without dependency manifests or
  configuration files is `not_applicable` for those scanners, not measured.
- **What the report carries.** One target, `artifact`. Findings are keyed by what was found:
  `trivy-<advisory>-<package>`, `trivy-config-<check>`, `trivy-secret-<rule>`. The same
  advisory in one package found twice is one finding with the worse severity. File paths,
  package locations and matched secret text never reach the report; a secret finding always
  makes the job unhealthy. The database revision is enforced by age but not recorded: the v1
  format has no field for it (finding provenance is stage 8).
- **No credentials.** An asset with `credentialRef` is refused: nothing here signs in to a
  registry. Each scan container is removed unconditionally; 60 s of the run stay reserved.

Acceptance against the real pinned image: `./gradlew :example-tests:trivyTest`
(`SecurityAuditTrivyIT`, tag `trivy`; the image must be pulled; the test fills
`example-tests/build/trivy-cache` once and pulls two public alpine images by digest). Two owned
repositories differ by a vulnerable Django, a root Dockerfile and a token in a script: the broken
one reports `trivy-cve-2019-14234-django`, `trivy-config-ds-0002` and `trivy-secret-github-pat`,
the fixed one none of them. A current alpine is measured, alpine 3.10 (end of life) and an image
that is not there are INCOMPLETE, no token or path reaches the report, and no scan container is
left behind. Offline: `TrivyAuditBridgeTest` (recorded Trivy output, every report imported by the
executor's importer) and `TrivyAuditAdapterTest` (preparation).

## Stage 6a: testssl.sh for network HTTPS endpoints

`TestsslAuditAdapter` checks NETWORK assets of kind `URL` with an `https://` location. Like the
ZAP adapter it does not drive the tool itself: it starts module-security's reviewed TLS
assessment as a process (`io.testforge.security.SecurityTestsslCli`), so the pinned image
(`ghcr.io/testssl/testssl.sh` 3.2.5 by digest), the fixed policy (`--protocols --std --fs
--server-defaults --vulnerable`, `--nodns min`, no `--phone-out`) and the redaction stay the
ones module-security already proves. The executor imports the report under engine `TESTSSL`.

```java
@Bean
SecurityAuditAdapter testssl() {
    return new TestsslAuditAdapter(
            Path.of(System.getProperty("java.home"), "bin", "java"),
            applicationClasspath,                   // absolute entries, module-security among them
            Path.of("/usr/local/bin/docker"),       // the executor clears PATH
            "3.2.5",                                // = the profile's TESTSSL version
            Set.of(),                               // host names the container maps to the Docker host
            600);                                   // seconds per endpoint (at most 1800)
}
```

```json
{"allowedHosts":["edge.example.test"],
 "assets":[{"id":"edge-tls","layer":"NETWORK","kind":"URL","location":"https://edge.example.test:8443"}],
 "engines":[{"engine":"TESTSSL","enabled":true,"version":"3.2.5"}]}
```

- **Endpoint only.** The location is reduced to `https://host:port` (443 when omitted); its
  path never reaches the scan. testssl.sh sends vulnerability probes, so the host must be in the
  profile's allowlist like every target. Credentials are refused.
- **What the report carries.** One target, `endpoint`. Each testssl.sh check id becomes a
  lower-case check (`testssl-tls1-1`, `testssl-cert-chain-of-trust`): measured coverage, plus a
  finding with testssl.sh's own severity when it rates the check LOW or worse. Only identifiers
  and CVE/CWE references are kept; certificate names, offered ciphers and other observed values
  never are.
- **Not clean unless measured.** An unreachable endpoint, a timeout, a `scanProblem`, an unknown
  entry shape or a non-zero exit testssl.sh does not explain leaves `tls-testssl` not_measured
  with no findings. When testssl.sh finishes but could not perform some checks (it exits
  non-zero and rates them WARN, as its fallback-SCSV probe does against a legacy server), the
  findings stay, those checks and `tls-testssl` are not_measured and the job is INCOMPLETE.
- **Local endpoints.** For an endpoint served on the scanning machine, list its host name in
  `hostAliases`: the container resolves it to the Docker host (host networking on Linux).

Acceptance against the real pinned image: `./gradlew :example-tests:securityTlsTest`
(`SecurityAuditTestsslIT`, tag `testssl`; pull the image first). Two owned loopback servers share a
self-signed certificate: the broken one offers TLS 1.0/1.1 with RSA key exchange only and reports
`testssl-tls1`, `testssl-tls1-1` and `testssl-fs` (INCOMPLETE: testssl.sh cannot run its downgrade
probe there); the fixed one offers TLS 1.2/1.3 with ECDHE, is MEASURED and reports none of them. Both
report the untrusted chain. A port with nothing listening is INCOMPLETE with no findings; no observed
value reaches the receipt and no container is left. Offline: `TestsslAuditAdapterTest` (preparation)
and module-security's `SecurityTestsslCliTest` (the bridge).

## Stage 6b: Nmap for explicit TCP ports on network hosts

`NmapAuditAdapter` checks NETWORK assets of kind `HOST` with an explicit port list. It starts
`NmapAuditBridge` (this module) as a process, which runs the native Nmap once as an unprivileged TCP
connect scan: no host discovery, DNS, ARP, service or OS detection and no NSE scripts. Nmap is not
bundled; install it separately (the project pins 7.993, as `tools/external-surface` does) and pass
its absolute path. The executor imports the report under engine `NMAP`.

```java
@Bean
SecurityAuditAdapter nmap() {
    return new NmapAuditAdapter(
            Path.of(System.getProperty("java.home"), "bin", "java"),
            applicationClasspath,                   // absolute entries, module-security-audit among them
            Path.of("/opt/homebrew/bin/nmap"),      // the executor clears PATH
            "7.993",                                // = the profile's NMAP version and `nmap --version`
            Set.of(443),                            // ports declared exposed on purpose
            120);                                   // seconds per host (at most 600)
}
```

```json
{"allowedHosts":["192.0.2.10"],
 "assets":[{"id":"edge-host","layer":"NETWORK","kind":"HOST","location":"192.0.2.10",
            "ports":[22,443,8080]}],
 "engines":[{"engine":"NMAP","enabled":true,"version":"7.993"}]}
```

- **Literal addresses only.** The location must be an IPv4 or IPv6 literal, so the address Nmap
  connects to is the approved one; a DNS name, multicast, unspecified or broadcast address is refused.
  Credentials are refused. Only the listed ports are touched (at most 100, the asset limit).
- **Inventory, not guesses.** One target, `host`. Every requested port gets a coverage row
  (`nmap-tcp-<port>`). An open port is a finding `nmap-open-tcp-<port>`: `info` when it is in the
  adapter's declared exposed ports, `medium` (OWASP API8:2023, unhealthy) when it is not. Closed and
  filtered ports are measured without a finding, with two exceptions found in the stage 9 pilot:
  when every requested port is filtered, nothing shows the host was reached and every port stays
  not_measured; a declared exposed port that did not accept a connection stays not_measured. No
  banner, service name or version is reported.
- **Not clean unless measured.** A different Nmap release, a failed or timed-out run, XML that does
  not describe exactly the requested scan (release, connect scan, port set, single address, finished
  successfully) leaves every port not_measured. A port Nmap left as `open|filtered` or did not report
  stays not_measured. Nmap's XML is parsed with document type declarations refused.

Acceptance against the real Nmap: `./gradlew :example-tests:nmapTest [-PnmapExecutable=/abs/nmap]`
(`SecurityAuditNmapIT`, tag `nmap`). On loopback, a declared listener is an info finding, an
undeclared one a medium finding, a closed port is measured clean, and the job is MEASURED; an asset
named `localhost` is refused and stays INCOMPLETE. Offline: `NmapAuditBridgeTest` (recorded Nmap
7.993 XML, every report imported by the executor's importer) and `NmapAuditAdapterTest` (preparation).

## Stage 7a: Nuclei header policy for service pages

`NucleiAuditAdapter` checks SERVICES assets of kind `URL`. It does not drive Nuclei itself: it starts
module-security's reviewed header scan as a process (`io.testforge.security.SecurityNucleiCli`), so the
pinned image (Nuclei 3.11.1 by digest), the single hash-checked `http-missing-security-headers`
template, the scoped read-only gateway and the redaction stay the ones module-security proves. There is
no broad or default template set. The executor imports the report under engine `NUCLEI`.

```java
@Bean
SecurityAuditAdapter nuclei() {
    return new NucleiAuditAdapter(
            Path.of(System.getProperty("java.home"), "bin", "java"),
            applicationClasspath,                   // absolute entries, module-security among them
            Path.of("/usr/local/bin/docker"),       // the executor clears PATH
            "3.11.1",                               // = the profile's NUCLEI version
            Map.of("/", "home", "/health", "health"), // literal GET pages and their aliases
            20,                                     // requests (at most 200, at least one per page)
            5,                                      // requests per second (at most 10)
            120);                                   // seconds (at most 600)
}
```

```json
{"allowedHosts":["orders.internal.test"],
 "assets":[{"id":"orders","layer":"SERVICES","kind":"URL","location":"https://orders.internal.test/api"}],
 "engines":[{"engine":"NUCLEI","enabled":true,"version":"3.11.1"}]}
```

- **Explicit pages only.** The asset URL is the service origin with an optional literal base path; the
  adapter's pages (1 to 50, literal paths, no query) are resolved below it. Only anonymous GETs to
  those pages pass the gateway; cookies and redirect locations never reach Nuclei. With a configured
  `SecurityAuditCredentials.Placement`, an asset's credential is added by the gateway; without one, an
  asset with `credentialRef` is refused.
- **Presence, not exploitability.** One coverage row per page (`nuclei-headers-v1`, target alias =
  the page alias). A missing header rule is an `info` finding with alias `<page alias>-<matcher>`
  (for example `home-content-security-policy`), OWASP API8:2023. Page aliases are at most 29
  characters so every finding alias fits.
- **Not clean unless measured.** A page that did not answer 2xx through the gateway, a failed,
  timed-out or unreadable run, or a template whose hash differs leaves every page not_measured.

Acceptance against the real image: `./gradlew :example-tests:securityNucleiTest` (`SecurityAuditNucleiIT`,
tag `nuclei`; pull the pinned image first). On loopback, a service without security headers gets info
findings on both pages, a hardened one is MEASURED with none, and a port with nothing listening stays
INCOMPLETE; pages behind a session cookie are MEASURED signed in and INCOMPLETE anonymously. Offline:
`SecurityNucleiCliTest` in module-security (the bridge) and `NucleiAuditAdapterTest` (preparation and
aliases).

## Stage 7b: Schemathesis for read-only API operations

`SchemathesisAuditAdapter` fuzzes APPLICATION assets of kind `URL` that carry a local OpenAPI document.
It does not drive Schemathesis itself: it starts module-api-fuzz's fuzz run as a process
(`io.testforge.api.fuzz.ApiFuzzAuditCli`), so the generated method policy, the command, the NDJSON
ingestion and the redaction stay the ones module-api-fuzz proves. The CLI is not bundled; install it
separately (see module-api-fuzz's README: `uv tool install schemathesis==4.24.3 --exclude-newer
2026-07-26T00:00:00Z`) and pass its absolute path. The executor imports the report under engine
`SCHEMATHESIS`.

```java
@Bean
SecurityAuditAdapter schemathesis() {
    return new SchemathesisAuditAdapter(
            Path.of(System.getProperty("java.home"), "bin", "java"),
            applicationClasspath,                     // absolute entries, module-api-fuzz among them
            Path.of("/home/ci/.local/bin/st"),        // the executor clears PATH
            "4.24.3",                                 // = the profile's SCHEMATHESIS version and `st --version`
            Map.of("GET /items/{id}", "item-read",    // every read-only operation of the document
                   "GET /health", "health"),
            25,                                       // examples per operation (at most 1000)
            424242,                                   // fixed seed: a finding can be reproduced
            300);                                     // seconds (at most 3600)
}
```

- **Read-only only.** GET, HEAD and OPTIONS; module-api-fuzz's generated `schemathesis.toml` also
  suppresses the unexpected methods Schemathesis would otherwise send in its coverage phase.
  Credentials are refused. Requests go straight to the service, so its host must be in the profile's
  allowlist; the volume is bounded by operations × examples and the time budget.
- **Defects, not exploits.** One coverage row `schemathesis-api-fuzz` per operation alias. Each failing
  check on an operation is a `low` finding `schemathesis-<check>` (for example
  `schemathesis-not-a-server-error`). Failure messages, generated requests and responses are never
  reported; reproduce from the seed.
- **Not clean unless measured.** An operation Schemathesis finished no scenario for stays not_measured.
  A different release, a failed, timed-out or errored run, or a finding on an operation without an alias
  leaves every operation not_measured. Give an alias to every read-only operation of the document.

Acceptance against the real CLI: `./gradlew :example-tests:schemathesisAuditTest
[-PschemathesisExecutable=/abs/st]` (`SecurityAuditSchemathesisIT`, tag `schemathesis`). On loopback, a
service whose `/api/report` returns 500 gets `low` findings on that operation only, the fixed service is
MEASURED with none, and a port with nothing listening stays INCOMPLETE. Offline: `ApiFuzzAuditCliTest` in
module-api-fuzz (the bridge) and `SchemathesisAuditAdapterTest` (preparation).

## Stage 8a: finding history, triage and gate

A local ledger file carries findings from run to run; a triage file accepts risks; the gate decides.
No database, server or UI.

```bash
# SecurityAuditCli (or the securityAudit task with -PauditHistory=... -PauditTriage=...)
run --enable-run --profile audit/profile.json --output build/security-audit \
    --history audit/history.json --triage audit/triage.json
```

```json
{"formatVersion":1,"accepted":[
  {"key":"<32 hex from the ledger>","reason":"compensating WAF rule, SEC-12","expires":"2027-03-01"}]}
```

- **Identity.** A finding's `key` is a hash of asset alias, engine, check and target alias only; the
  same issue from two engines stays two findings, each with its engine release, first/last seen and
  reopen count. Severity is the engine's; `confidence` and `exposure` are separate and stay `null`
  until a source supplies them.
- **Resolution.** An open finding absent from a run is RESOLVED only if that run's job for the same
  asset and engine was MEASURED. Incomplete, blocked, disabled or missing jobs change nothing; a
  resolved finding reported again reopens.
- **Gate.** Open findings of severity critical, high or medium block unless a current acceptance
  covers them. Acceptances need a reason (at most 500 characters) and an expiry at most a year ahead;
  expired ones cover nothing and are listed, and acceptances of findings that are no longer open are
  listed as stale. Any incomplete or blocked job fails the gate. The verdict is written as
  `gate-*/security-audit-gate.json`; exit codes: 0 passed, 2 open findings block, 3 not measured.

Tests: `SecurityAuditHistoryTest`, `SecurityAuditGateTest`, `SecurityAuditCliTest`
(`historyAndTriageTurnARunIntoAGateVerdict`).

## Stage 9: pilot

`./gradlew :example-tests:securityAuditPilot` runs the audit against two public systems whose owners
invite scanning (rest.vulnweb.com with ZAP and Nuclei, scanme.nmap.org with Nmap) and writes each
system's report, ledger, gate verdict, DefectDojo export and summary to
`example-tests/build/security-audit-pilot/`. It reaches the internet and is never part of a build
(tag `pilot`). Results, the defect it found and the MVP boundary: `docs/security-audit-pilot.md`.

## Authenticated scans (ZAP and Nuclei)

The pilot's main gap: an API behind authentication could only be reported INCOMPLETE. ZAP and Nuclei
now scan signed in. The profile still holds no secret, only a reference:

```json
{"id":"orders-api","layer":"APPLICATION","kind":"URL","location":"https://orders.test.internal",
 "openApi":"/absolute/openapi.json","credentialRef":"orders-reader"}
```

The application decides where the credential goes and where it comes from:

```java
@Bean
SecurityAuditAdapter zap() {
    return new ZapAuditAdapter(java, classpath, docker, "2.17.0", operations, 300, 10, 240,
            SecurityAuditCredentials.Placement.header("Authorization", "Bearer"));
    // or Placement.header("X-Api-Key", null), Placement.cookie(), Placement.query("api_key")
}

@Bean
SecurityAuditExecutionContext.Secrets auditSecrets() {
    // orders-reader -> environment variable TESTFORGE_AUDIT_CREDENTIAL_ORDERS_READER
    return SecurityAuditCredentials.environment();
}
```

- **The scanner never holds the credential.** The value travels in the bridge's private stdin job;
  module-security's scoped gateway adds it to each request it forwards to the target, and drops any
  `Authorization`, `Cookie` or `X-Api-Key` header the scanner sends. The scanner's files, the report
  and the ledger never contain it; the executor fails the attempt (SECRET_LEAK) if the value appears
  in the bridge's arguments or output, for example when the service echoes it back.
- **Static credentials only.** A token, API key, Basic value (`Placement.header("Authorization",
  "Basic")` with the Base64 pair) or session cookie that stays valid for the scan. No login flow and
  no refresh: a credential that expires mid-scan turns the remaining operations into 401, and they
  stay not_measured. The value is 8 to 4096 printable ASCII characters without spaces; a cookie is
  the whole `name=value` pair.
- **One identity per asset.** The coverage rows carry the reference as their role; the imported report
  drops it. To compare roles, declare one asset per role on the same URL.
- **Not clean unless measured, signed in too.** A rejected credential behaves like the locked API:
  401 everywhere, nothing measured, INCOMPLETE.
- **Read-only, as before.** Signing in widens what a GET can reach, not what the scan may do: writes
  stay refused by the gateway.
- The resolver is yours to replace: any `Secrets` bean (a vault client, a file outside the
  repository) works; `environment()` is the CI default. Scanner processes start with an emptied
  environment, so they never inherit the variable.

Acceptance: `SecurityAuditZapIT` (Bearer header) and `SecurityAuditNucleiIT` (session cookie), each
scanning one guarded loopback service signed in and anonymously. Offline: `SecurityAuditCredentialsTest`,
the adapter tests and module-security's bridge tests (a scanner forging its own `Authorization` header
is overridden; cookie and query placements).

## Stage 8b: DefectDojo export

TestForge does not build its own finding store or UI. For long-lived management across teams,
import the ledger into a self-hosted DefectDojo through its community **Generic Findings Import**
parser; no paid connector and no network call from TestForge.

```bash
# SecurityAuditCli (or the securityAudit task with -PauditCommand=export -PauditHistory=...)
export --profile audit/profile.json --output build/security-audit \
    --history audit/history.json --triage audit/triage.json
```

The report `defectdojo-*/defectdojo-findings.json` is uploaded by you (UI or `import-scan` /
`reimport-scan` API with scan type "Generic Findings Import"):

- Test Type `TestForge Security Audit`; one finding per ledger entry, open and resolved.
- `unique_id_from_tool` is the ledger key. DefectDojo's default reimport matching for this parser
  hashes title and description, so both carry only identity (asset, engine, check, target, key) and
  never change between runs; no DefectDojo configuration is needed.
- Open entries are `active`; resolved ones `is_mitigated` with `mitigated` = resolution time; an
  open entry with a current acceptance is `risk_accepted`, inactive, with "Risk accepted until
  <date>: <reason>" as `mitigation`. Severity is capitalised (`High`); `date` is the first-seen day.
- Verified against DefectDojo 3.6.1 (local Docker Compose): import, then reimport into the same
  test created no duplicates, closed the resolved finding with its resolution time, marked the
  accepted one risk accepted, and reactivated a resolved finding reported again.
- Limits of reimport, as DefectDojo behaves: it updates statuses, not texts, so a `mitigation` added
  later does not reach an existing finding; and it never lifts risk acceptance. Once a finding is
  risk accepted in DefectDojo, its expiry is managed there.
- Only aliases, engine, check, severity, provenance and times are exported — never hosts, URLs,
  evidence or credentials — and only fields the parser knows (it rejects unknown keys).
- The export runs nothing and fails (exit 3) when the history file does not exist, so an unwritten
  history never looks like a clean system. The ledger and gate stay the source of truth;
  acceptances made in DefectDojo do not flow back.

Tests: `SecurityAuditDefectDojoTest`, `SecurityAuditCliTest`
(`exportWritesTheHistoryAsADefectDojoImportWithoutRunningAnything`).
