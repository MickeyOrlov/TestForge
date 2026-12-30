"""Safe, structured recovery hints. Do not copy logs or response bodies into the CLI."""
import json
import re
from pathlib import Path
import xml.etree.ElementTree as ET

HINTS = {
    "a11y": "Open the axe report and check the failing rule and element in the saved HTML.",
    "api-codegen": "Check bundled references and inspect the first generated client compile error.",
    "api-discovery": "Supply a bundled OpenAPI 3 JSON or YAML document with at least one operation.",
    "api-explorer": "Compare the exact method, template, status and response schema. For live GETs review skipped operations in live.json, scope (/ for all paths), parameters and headerEnv.",
    "api-fuzz": "Use one absolute URL per line without fragments. Remove secrets from paths first.",
    "auth": "Verify TESTFORGE_ROLE_TOKEN is set for the selected test role and review the expected status.",
    "contract": "Compare the payload with the required fields and types in the bundled schema.",
    "contract-monitor": "Inspect added, removed and changed paths in diff.json before updating the baseline.",
    "data": "Match every %{name}% placeholder to a string variable.",
    "db": "Compare the CSV header, column and expected value. For live checks verify the isolated database and credentials.",
    "db-contract": "Check schema names and nonempty v2 snapshots, then review changes.json.",
    "faults": "Compare each named upstream with the exact host and port in the reviewed allowlist.",
    "flow": "Compare the declared steps to path.json and verify both terminal states.",
    "gherkin": "Match each feature placeholder to a supplied scenario variable.",
    "http": "Check the local port and path. Expect 200 for probes. For JSON cases verify status, full body and environment bindings.",
    "kafka": "Check topic, key and payload. For live mode send a fresh test event after the ready marker.",
    "load": "Review p95, failed or empty thresholds and dropped iterations in metrics.json.",
    "mail": "Verify the Mailpit message ID, intended recipient and subject substring.",
    "mobile-appium": "Check the device key in the matrix. For live mode verify the local hub and initial screen.",
    "mock": "Compare the literal captured GET path with the expected WireMock path in match.json.",
    "quality": "Read the gate failures in quality.json and compare executed tests with minTests.",
    "rabbitmq": "Check exchange, routing key and payload. In live mode trigger the event after the ready marker.",
    "reporting": "Verify the evidence is readable UTF-8 and the output directory is writable.",
    "security": "Review passive.json against the captured status, headers and body.",
    "security-audit": "Check the v1 audit profile, measurement flags, job status and completeness.",
    "state": "Ensure the state tag resolves to one of the approved fixture targets.",
    "web": "Check the local page, redirect destination and HTTP response status.",
    "web-playwright": "Check the page, selector visibility and expected text in Chromium.",
}


def live_facts(live):
    """What a live run did not prove, so a green one is not read as more than it is."""
    facts = dict(bodiesChecked=live["bodiesChecked"])
    if live["unsentHeaders"]:
        facts["unsentHeaders"] = live["unsentHeaders"]
    if live["access"]:
        verdicts = list(live["access"].values())
        facts["access"] = {v: verdicts.count(v) for v in sorted(set(verdicts))}
    elif live["checked"] and not live["bodiesChecked"]:
        facts["warning"] = "The spec describes none of the received bodies. Only status codes and media types were compared."
    return facts


def explain_live(live):
    """A more specific code when the statuses already tell the cause."""
    if live["access"] or live["accessProblem"]:
        if live["failed"]:
            return dict(code="ACCESS_OPEN", action="The second user got a nonempty 2xx body for these objects. "
                        "Compare both responses by hand. Leave out parameters of objects that are shared on purpose.")
        return dict(code="ACCESS_NOT_PROVEN", action=live["accessProblem"] or HINTS["api-explorer"])
    statuses = [live["checked"][key]["status"] for key in live["failed"]]
    if statuses and statuses.count(401) * 2 > len(statuses):
        action = "Most failures are 401, so the service did not accept the credentials. Check the headerEnv values."
        if live["unsentHeaders"]:
            action = ("Most failures are 401 and the spec does not declare " + ", ".join(live["unsentHeaders"])
                      + ". Undeclared headers are not sent. Set sendUndeclaredHeaders=true or declare them in the spec.")
        return dict(code="AUTH_REJECTED", action=action)
    return {}


def download_limited(out):
    try:
        return "status code 429" in (Path(out) / "gradle.log").read_text(errors="replace")
    except OSError:
        return False


def failure(name, stage, out, suites):
    if (stage != "test" or not suites) and download_limited(out):
        return dict(code="DEPENDENCY_DOWNLOAD_LIMITED", action="A dependency repository answered 429 Too Many Requests. "
                    "Wait a minute and repeat with --update. Downloaded files are kept.")
    if stage != "test" or not suites:
        return dict(code="BUILD_FAILED", action="Check the Gradle log, JDK 21 and dependency cache before retrying.")
    errors, failed = [], []
    for path in suites:
        try:
            suite = ET.parse(path).getroot()
        except (OSError, ET.ParseError):
            continue
        for case in suite.findall("testcase"):
            for item in case:
                if item.tag in ("failure", "error"):
                    if name == "http" and re.fullmatch(r"case-[A-Za-z0-9_-]{1,60}", case.get("name", "")):
                        failed.append(case.get("name")[5:])
                    errors.append(item.get("type", "unknown").split(".")[-1])
    diagnostic = dict(code="CHECK_FAILED", action=HINTS[name], exceptions=sorted(set(errors))[:5])
    if failed:
        diagnostic["failed"] = failed[:10]
    if name == "api-explorer":
        path = Path(out) / "build/project"
        for filename in ("live.json", "mismatches.json"):
            if (path / filename).is_file():
                try:
                    report = json.loads((path / filename).read_text())
                except (OSError, ValueError):
                    continue
                if filename == "live.json":
                    diagnostic["failed"] = report["failed"][:10]
                    diagnostic["skipped"] = len(report["skipped"])
                    diagnostic.update(live_facts(report))
                    diagnostic.update(explain_live(report))
                else:
                    diagnostic["issues"] = [dict(kind=m["kind"], location=m["location"]) for m in report[:10]]
    return diagnostic
