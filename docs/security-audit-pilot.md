# Security audit pilot (stage 9)

Date: 2026-12-13. Runner: one macOS workstation (arm64, Docker Desktop 29.6.1), local build of
`main` after stage 8. Repeat with `./gradlew :example-tests:securityAuditPilot` (internet access,
Docker, Nmap 7.993); evidence lands in `example-tests/build/security-audit-pilot/<system>/`.

## Systems

Only public systems whose owners invite scanning, with low request budgets:

| System | Owner's invitation | Assets and engines | Budget |
|---|---|---|---|
| rest.vulnweb.com | Invicti's deliberately vulnerable REST API for scanner testing | `rest-api` APPLICATION URL: ZAP 2.17.0 API scan of 8 read operations; `rest-site` SERVICES URL: Nuclei 3.11.1 header checks on `/` and `/docs/` | ZAP 300 requests at 5/s, Nuclei 20 at 2/s |
| scanme.nmap.org (45.33.32.156) | The Nmap project's host for practising port scans | `scanme` NETWORK HOST: Nmap 7.993 connect scan of 22, 80, 9929, 31337; 22 and 80 declared exposed | 4 ports |

The two profiles are independent (own profile id, allowlist, engines and budget).
testphp.vulnweb.com, the planned second web target, did not answer from this network (timeouts
on 80 and 443) and was left out.

## Results

| System / job | Status | Coverage | Findings | Duration |
|---|---|---|---|---|
| rest-vulnweb / Nuclei | MEASURED | 2/2 pages | 20 info: 10 missing security headers on each page | 2 s |
| rest-vulnweb / ZAP | INCOMPLETE | 0 operations | none | 36 s |
| scanme / Nmap | INCOMPLETE (after fix) | 0/4 ports | none | 3 s |

Gate (fail on critical/high/medium): failed for both systems, on incomplete jobs, not on findings.
The ledgers, gate verdicts and DefectDojo exports were written for each system.

- **Detections.** All 20 Nuclei findings were checked by hand against the response headers: the
  10 headers are absent on both pages. No false positives in the strict sense. One is noise:
  `strict-transport-security` is reported on a plain-HTTP site, where HSTS has no effect.
- **Missed by the selected checks.** The site discloses `Server: Apache/2.4.25` and
  `X-Powered-By: PHP/7.1.26`; the pinned Nuclei header matchers only look for missing headers, so
  version disclosure is not covered.
- **ZAP.** Every API operation needs authentication and answered 401. The ZAP adapter refuses
  credentials by design (v1), so nothing was measured and the job is INCOMPLETE — the intended
  result for a locked API, the same as the acceptance test's `locked` service.
- **Nmap.** scanme.nmap.org did not answer at all from this network: every port `filtered`, and
  plain HTTP to it timed out.

## Defect found and fixed

The first scanme run reported **MEASURED, 4/4 ports, 0 findings, healthy, gate passed** for a host
this runner never reached: the Nmap bridge counted `filtered` as a measured state. That is the
"unmeasured reads as clean" failure the audit exists to prevent. `NmapAuditBridge` now:

- leaves every port not_measured when all requested ports are `filtered` (no connection and no
  refusal: nothing shows the host was reached);
- leaves a port not_measured when it is declared exposed but did not accept a connection.

A refused (`closed`) port still counts as measured, since the refusal proves the host answered.
Covered by `NmapAuditBridgeTest`; the rerun reported scanme INCOMPLETE.

## Setup effort

| System | Effort | What took the time |
|---|---|---|
| rest-vulnweb | about 15 minutes | No OpenAPI is published (only apidoc), so a read-only OpenAPI was written by hand (`example-tests/src/test/resources/pilot/`); operation aliases for ZAP, page aliases for Nuclei |
| scanme | about 5 minutes | The Nmap adapter accepts literal addresses only, so the name was resolved by hand |

Tool installation: Nmap via Homebrew; pinned ZAP and Nuclei images (about 1.9 GB together).
All were removed after the pilot.

## Unsupported cases and MVP boundary

- **Authenticated scanning** was the main gap: ZAP and Nuclei refused credentials, so any API
  behind authentication was reported INCOMPLETE. Closed after the pilot for static credentials
  (token, API key, Basic value or session cookie from a `credentialRef`, sent only by the gateway;
  module-security-audit README, "Authenticated scans"). Still unsupported: login flows and token
  refresh during a scan. rest.vulnweb.com publishes no test account, so the signed-in scan was
  verified on owned loopback services, not on the pilot system.
- **Reachability is per runner.** Network results describe what this runner can reach. A host that
  is unreachable is now reported INCOMPLETE instead of clean, but the audit cannot tell a firewall
  from an outage.
- **Hand-written inputs:** an OpenAPI when none is published, literal IPs for Nmap.
- **Published artifacts** were not used: the pilot ran from the local build, because no release
  containing stages 4-8 is published yet. Repeat on internal systems from a published release
  before treating the MVP as handed off.

MVP boundary: stages 1-8 as built, with no UI and no own storage (DefectDojo optional). The pilot
confirmed the core guarantees: runs stayed bounded and cleaned up, reports leaked no local paths, the
gate failed on what was not measured, and the defect above was caught because the pilot insisted
on that rule.
