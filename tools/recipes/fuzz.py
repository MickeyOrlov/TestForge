"""Run the real Schemathesis against a local API and group what it found.

Schemathesis generates, sends and judges every request. This file installs the tested release,
keeps the session and the credentials safe, and turns hundreds of failures into a few causes.
It needs no JDK: module-api-fuzz is the same adapter for Java suites and CI gates.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from urllib.parse import urlparse

import engine
import project

VERSION = "4.24.3"
# 4.24.3 accepts any newer jsonschema-rs, and newer releases break it. See module-api-fuzz/README.md.
REQUIREMENTS = ["schemathesis==" + VERSION, "jsonschema-rs==0.49.1"]
WRITES = ("POST", "PUT", "PATCH", "DELETE")
# One such call ends the session or locks the account, and every later answer is 401.
SESSION = re.compile(r"log[-_]?(out|off)|sign[-_]?(out|off)", re.I)
ACCOUNT = re.compile(r"log[-_]?in\b|sign[-_]?in\b|passw|revoke|deactivate|refresh[-_]?token|(auth|token)/refresh", re.I)
SELF = re.compile(r"/(me|self|account|profile)/?$", re.I)
DEFECTS = {
    "not_a_server_error": "The service answers 5xx",
    "ignored_auth": "The spec requires credentials, the service answers without valid ones",
    "use_after_free": "A deleted object is still served",
    "ensure_resource_availability": "A created object is not found",
    "response_schema_conformance": "The body does not match the documented schema",
}


def cache():
    base = Path.home() / "Library/Caches" if sys.platform == "darwin" else Path(os.getenv("XDG_CACHE_HOME") or Path.home() / ".cache")
    return base / "testforge" / ("schemathesis-" + VERSION)


def release(command):
    try:
        out = subprocess.run([command, "--version"], capture_output=True, text=True, timeout=30).stdout
    except (OSError, subprocess.TimeoutExpired):
        return None
    found = re.search(r"\d+\.\d+\.\d+", out)
    return found[0] if found else None


def interpreter():
    for name in ("python3.13", "python3.12", "python3.11", "python3.10", "python3"):
        path = shutil.which(name)
        if path and subprocess.run([path, "-c", "import sys,venv,ensurepip;sys.exit(sys.version_info<(3,10))"],
                                   capture_output=True).returncode == 0:
            return path
    return None


def tool():
    """The tested release from PATH or the user cache. Installs it into the cache once."""
    home = cache()
    ours = str(home / "bin/st")
    for command in (shutil.which("st"), ours):
        if command and release(command) == VERSION:
            return command, False
    uv, python = shutil.which("uv"), interpreter()
    if not uv and not python:
        return None, False
    shutil.rmtree(home, ignore_errors=True)
    home.parent.mkdir(parents=True, exist_ok=True)
    if uv:
        steps = [[uv, "venv", "-q", "--python", python or "3.12", str(home)],
                 [uv, "pip", "install", "-q", "--python", str(home / "bin/python"), *REQUIREMENTS]]
    else:
        steps = [[python, "-m", "venv", str(home)],
                 [str(home / "bin/python"), "-m", "pip", "install", "-q", "--disable-pip-version-check", *REQUIREMENTS]]
    for step in steps:
        done = subprocess.run(step, capture_output=True, text=True)
        if done.returncode:
            shutil.rmtree(home, ignore_errors=True)
            raise ValueError("Could not install Schemathesis: " + (done.stderr.strip().splitlines() or ["no output"])[-1][:300])
    return ours, True


def document(spec, port):
    """The spec text: a bundled file, or the one the service publishes."""
    if spec and not spec.startswith("/"):
        path = Path(spec)
        return json.loads(project.validate("spec", path.name, "openapi", path.parent, engine.bundled))
    if spec and Path(spec).is_file():
        return json.loads(project.validate("spec", spec, "openapi", Path("/"), engine.bundled))
    url = "http://127.0.0.1:" + str(port) + (spec or "/openapi.json")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(url, timeout=15) as answer:
            doc = json.loads(answer.read())
    except (OSError, ValueError):
        raise ValueError("No OpenAPI JSON at " + url + ". Start the service or pass --spec with a file or URL path")
    engine.bundled(doc)
    if not isinstance(doc, dict) or not str(doc.get("openapi", "")).startswith("3."):
        raise ValueError("Expected OpenAPI 3 at " + url)
    return doc


def select(doc, write, extra):
    """Split the documented operations into the ones to send and the ones to leave alone, with the reason."""
    run, skipped = [], {}
    for path, item in doc.get("paths", {}).items():
        for method, operation in item.items():
            method = method.upper()
            if method not in ("GET", "HEAD", "OPTIONS") + WRITES or not isinstance(operation, dict):
                continue
            label, text = method + " " + path, path + " " + str(operation.get("operationId", ""))
            if method in WRITES and not write:
                skipped[label] = "write"
            elif any(part.lower() in label.lower() for part in extra):
                skipped[label] = "excluded"
            elif (SESSION.search(text) or method in WRITES and ACCOUNT.search(text)
                  or method == "DELETE" and SELF.search(path)):
                skipped[label] = "session"
            else:
                run.append(label)
    return run, skipped


def settings(headers, params, skipped):
    """Schemathesis configuration. Header values stay in the environment."""
    quote = json.dumps  # a JSON string is a valid TOML basic string
    lines = ["[phases.coverage]", "unexpected-methods = []"]
    if headers:
        lines += ["", "[headers]"] + [quote(k) + " = " + quote("${" + v + "}") for k, v in headers.items()]
    if params:
        lines += ["", "[parameters]"] + [quote(k) + " = " + quote(v) for k, v in params.items()]
    for label, reason in skipped.items():
        if reason != "write":
            lines += ["", "[[operations]]", "include-name = " + quote(label), "enabled = false"]
    return "\n".join(lines) + "\n"


def cause(name, message, case, status, documented):
    """One key per probable cause. Schemathesis has already shrunk the request to what is needed to fail."""
    if name == "not_a_server_error":
        query = sorted(set(case.get("query") or {}) & documented)
        sent = ["query " + key for key in query] + (["request body"] if "body" in case else [])
        # Without input there is nothing in common between two operations.
        return str(status) + (" with " + ", ".join(sent) if sent else " on " + case["method"] + " " + case["path"])
    if name == "status_code_conformance":
        return "status " + str(status) + " is not documented"
    if name == "response_schema_conformance":
        # The message quotes the response, so only the place in the spec is kept.
        place = re.search(r"Schema at (\S+?):?\n", message)
        return "status " + str(status) + (" at " + place[1] if place else "")
    if name == "negative_data_rejection":
        part = re.search(r"Invalid component: (.+)", message)
        return part[1][:120] if part else "invalid input"
    return message.split("\n")[0][:120]


def shell(value):
    return "'" + str(value).replace("'", "'\\''") + "'"


def curl(request, headers):
    """A request to repeat by hand. Credentials are named, never printed."""
    parts = ["curl -i -X " + request["method"]]
    names = {name.lower(): var for name, var in headers.items()}
    for name, values in (request.get("headers") or {}).items():
        if name.lower() in names:
            parts.append('-H "' + name + ": $" + names[name.lower()] + '"')
        elif name.lower() == "content-type":
            parts.append("-H " + shell(name + ": " + values[0]))
    body = (request.get("body") or {}).get("$base64")
    if body:
        import base64
        raw = base64.b64decode(body)
        try:
            text = raw.decode()
        except UnicodeDecodeError:
            text = None
        parts.append("--data-raw " + shell(text) if text is not None and len(text) <= 2000 else "# body omitted")
    return " ".join(parts + [shell(request["uri"])])


def queries(doc):
    """Documented query parameter names. The fuzzer also sends names of its own."""
    shared = doc.get("components", {}).get("parameters", {})
    names = set()
    for item in doc.get("paths", {}).values():
        for operation in [item] + [value for value in item.values() if isinstance(value, dict)]:
            for parameter in operation.get("parameters", []):
                parameter = shared.get(str(parameter.get("$ref", "")).rsplit("/", 1)[-1], parameter)
                if parameter.get("in") == "query":
                    names.add(parameter.get("name"))
    return names


def summarize(stream, headers, documented):
    """Group failures by check and cause, and report which operations ever answered 2xx."""
    groups, statuses, errors = {}, {}, {}
    cases, finished = 0, False
    for line in stream:
        try:
            event = json.loads(line)
        except ValueError:
            continue  # a killed run leaves half a line
        kind = next(iter(event), None)
        payload = event.get(kind)
        if kind == "EngineFinished":
            finished = payload.get("stop_reason") == "completed"
        elif kind == "NonFatalError":
            error = payload.get("value") or {}
            key = (str(payload.get("label")), str(error.get("type")))
            errors[key] = errors.get(key, 0) + 1
        if kind != "ScenarioFinished":
            continue
        recorder = payload["recorder"]
        interactions = recorder.get("interactions") or {}
        for ident, exchange in interactions.items():
            case = recorder["cases"].get(ident, {}).get("value")
            answer = exchange.get("response")
            if not case or not answer:
                continue
            cases += 1
            seen = statuses.setdefault(case["method"] + " " + case["path"], {})
            seen[answer["status_code"]] = seen.get(answer["status_code"], 0) + 1
        for ident, checks in (recorder.get("checks") or {}).items():
            exchange = interactions.get(ident) or {}
            case = recorder["cases"][ident]["value"]
            status = (exchange.get("response") or {}).get("status_code")
            for check in checks:
                if check["status"] != "failure":
                    continue
                failure = (check.get("failure_info") or {}).get("failure") or {}
                name = check["name"]
                if name == "status_code_conformance" and (status or 0) >= 500:
                    continue  # not_a_server_error reports the same answer
                key = (name, cause(name, str(failure.get("message") or ""), case, status, documented))
                group = groups.setdefault(key, dict(check=name, cause=key[1], status=status, cases=0, operations={}))
                group["cases"] += 1
                label = case["method"] + " " + case["path"]
                request = exchange.get("request")
                if request and label not in group["operations"]:
                    group["operations"][label] = curl(request, headers)
    defects, review = [], []
    for group in groups.values():
        status = group.pop("status") or 0
        # 501 and 503 usually mean an integration that is not configured on this stand.
        serious = group["check"] in DEFECTS and not (
            group["check"] == "not_a_server_error" and status in (501, 503)
            or group["check"] == "response_schema_conformance" and not 200 <= status < 300)
        (defects if serious else review).append(group)
    order = list(DEFECTS)
    defects.sort(key=lambda g: (order.index(g["check"]), -len(g["operations"]), g["cause"]))
    review.sort(key=lambda g: (-len(g["operations"]), g["check"], g["cause"]))
    return dict(defects=defects, review=review, statuses=statuses, cases=cases, finished=finished,
                errors=[dict(operation=k[0], type=k[1], count=v) for k, v in sorted(errors.items())])


def unreached(statuses):
    """Operations that never answered 2xx: nothing past the first refusal was tested there."""
    result = {}
    for label, seen in sorted(statuses.items()):
        if any(200 <= status < 300 for status in seen):
            continue
        usual = max(seen, key=lambda status: (seen[status], status))
        reason = ("no access" if usual in (401, 403) else "no such object, pass a real id with --param"
                  if usual == 404 else "input refused" if 400 <= usual < 500 else "status " + str(usual))
        result.setdefault(reason, []).append(label)
    return result


def markdown(summary, facts):
    lines = ["# Schemathesis " + VERSION + " on 127.0.0.1:" + str(facts["port"]), "",
             "Operations sent: " + str(facts["operations"]) + ". Requests judged: " + str(summary["cases"])
             + ". Seed: " + str(facts["seed"]) + ".", ""]
    if not summary["finished"]:
        lines += ["**The run did not finish.** Treat this as a partial result.", ""]
    lines += ["## Likely defects", ""] if summary["defects"] else ["No likely defects found.", ""]
    for group in summary["defects"]:
        lines += ["### " + DEFECTS[group["check"]] + ": " + group["cause"], "",
                  str(len(group["operations"])) + " operations, " + str(group["cases"]) + " failing requests.", ""]
        for label, command in list(group["operations"].items())[:50]:
            lines += ["- `" + label + "`", "", "  ```sh", "  " + command.replace("\n", "\n  "), "  ```", ""]
    if summary["review"]:
        lines += ["## Spec and input rules", "", "Usually the spec is incomplete, not the service broken.", "",
                  "| Check | Cause | Operations |", "|---|---|---|"]
        for group in summary["review"]:
            lines.append("| " + group["check"] + " | " + group["cause"].replace("|", "\\|") + " | "
                         + str(len(group["operations"])) + " |")
        lines.append("")
    missed = unreached(summary["statuses"])
    if missed:
        lines += ["## Never answered 2xx", "", "Little was tested here.", ""]
        for reason, labels in missed.items():
            lines += ["- " + reason + ": " + ", ".join("`" + label + "`" for label in labels)]
        lines.append("")
    if facts["skipped"]:
        lines += ["## Not sent", ""]
        for reason in sorted(set(facts["skipped"].values())):
            labels = [k for k, v in facts["skipped"].items() if v == reason]
            lines.append("- " + reason + ": " + (str(len(labels)) + " operations, add --write on a disposable service"
                         if reason == "write" else ", ".join("`" + label + "`" for label in labels)))
        lines.append("")
    if summary["errors"]:
        lines += ["## Not executed cleanly", ""]
        lines += ["- `" + e["operation"] + "`: " + e["type"] + " (" + str(e["count"]) + ")" for e in summary["errors"]] + [""]
    return "\n".join(lines)


def run(port, out, spec=None, base=None, headers=None, params=None, exclude=(), write=False,
        examples=50, rate=None, seed=1, timeout=600):
    project.validate("port", port, "port", None, None)
    headers, params = headers or {}, params or {}
    project.validate("header", headers, "headerEnv", None, None)
    project.validate("param", params, "params", None, None)
    missing = [var for var in headers.values() if not os.getenv(var)]
    if missing:
        raise ValueError("Set " + ", ".join(missing) + " to the whole header value, for example 'Bearer <token>'")
    if not 1 <= examples <= 1000 or not 1 <= timeout <= 3600:
        raise ValueError("Expected 1..1000 examples and 1..3600 seconds")
    if rate and not re.fullmatch(r"[1-9]\d*/[smh]", rate):
        raise ValueError("Expected --rate such as 100/m")
    out = Path(out).absolute()
    if out.exists() or out.is_symlink():
        raise ValueError("Choose a fresh output directory to preserve previous results")
    doc = document(spec, port)
    if base is None:
        servers = doc.get("servers") or [{}]
        base = urlparse(str(servers[0].get("url", ""))).path if isinstance(servers[0], dict) else ""
    base = "/" + base.strip("/")
    project.validate("base-path", base, "route", None, None)
    chosen, skipped = select(doc, write, exclude)
    if not chosen:
        raise ValueError("No operations left to send. Check --exclude, or add --write on a disposable service")
    command, installed = tool()
    if not command:
        return dict(status="BLOCKED", diagnostic=dict(
            code="ENVIRONMENT", action="Install uv or Python 3.10+ so that forge can install Schemathesis " + VERSION))
    out.mkdir(parents=True, mode=0o700)
    (out / ".gitignore").write_text("*\n")
    (out / "openapi.json").write_text(json.dumps(doc))
    (out / "schemathesis.toml").write_text(settings(headers, params, skipped))
    args = [command, "--config-file", str(out / "schemathesis.toml"), "run", str(out / "openapi.json"),
            "-u", "http://127.0.0.1:" + str(port) + base.rstrip("/"), "-n", str(examples), "--seed", str(seed),
            "--max-redirects", "0", "--output-sanitize", "true", "--no-color"]
    for method in ("GET", "HEAD", "OPTIONS") + (WRITES if write else ()):
        args += ["--include-method", method]
    if rate:
        args += ["--rate-limit", rate]
    env = dict(os.environ, NO_PROXY="127.0.0.1,localhost", no_proxy="127.0.0.1,localhost")
    # The event stream keeps the real header values even with --output-sanitize, so it never reaches the output directory.
    with tempfile.TemporaryDirectory(prefix="forge-fuzz-") as tmp, (out / "schemathesis.log").open("w") as log:
        try:
            code = subprocess.run(args + ["--report", "ndjson", "--report-dir", tmp], cwd=tmp, env=env,
                                  stdout=log, stderr=subprocess.STDOUT, timeout=timeout).returncode
        except subprocess.TimeoutExpired:
            code = None
        reports = list(Path(tmp).glob("*.ndjson"))
        if not reports:
            return dict(status="ERROR", output=str(out), log=str(out / "schemathesis.log"), diagnostic=dict(
                code="TOOL_FAILED", action="Schemathesis wrote no report. Read the log."))
        with reports[0].open(encoding="utf-8") as stream:
            summary = summarize(stream, headers, queries(doc))
    facts = dict(port=port, seed=seed, operations=len(chosen), skipped=skipped)
    (out / "report.md").write_text(markdown(summary, facts))
    missed = unreached(summary["statuses"])
    (out / "report.json").write_text(json.dumps(dict(facts, tool="schemathesis " + VERSION, cases=summary["cases"],
        finished=summary["finished"], defects=summary["defects"], review=summary["review"],
        unreached=missed, errors=summary["errors"]), indent=2))
    result = dict(
        status="FAILED" if summary["defects"] else "PASSED", tool="schemathesis " + VERSION, installed=installed,
        operations=len(chosen), requests=summary["cases"], finished=summary["finished"],
        defects=[dict(problem=DEFECTS[g["check"]], cause=g["cause"], operations=len(g["operations"]),
                      example=next(iter(g["operations"].values()), None)) for g in summary["defects"][:10]],
        defectCount=len(summary["defects"]),
        review={g["check"] + ": " + g["cause"]: len(g["operations"]) for g in summary["review"][:10]},
        notSent={reason: list(skipped.values()).count(reason) for reason in sorted(set(skipped.values()))},
        unreached={reason: len(labels) for reason, labels in missed.items()},
        report=str(out / "report.md"), log=str(out / "schemathesis.log"))
    answers = {}
    for seen in summary["statuses"].values():
        for status, count in seen.items():
            answers[status] = answers.get(status, 0) + count
    reached = len(summary["statuses"]) - sum(map(len, missed.values()))
    if answers.get(429):
        result["warning"] = "The service answered 429 to " + str(answers[429]) + " requests. Repeat with --rate, for example 100/m."
    if not summary["cases"] or code not in (0, 1, None):
        result.update(status="ERROR", diagnostic=dict(code="TOOL_FAILED", action="Schemathesis exited with "
                                                      + str(code) + ". Read the log."))
    elif not reached and not summary["defects"]:
        refused = len(missed.get("no access", [])) * 2 > sum(map(len, missed.values()))
        result.update(status="NOT_MEASURED", diagnostic=dict(
            code="AUTH_REJECTED" if refused else "NOTHING_REACHED",
            action="No operation answered 2xx. " + ("Pass credentials with --header Authorization=TESTFORGE_HEADER_AUTH."
                                                   if refused else "Check --base-path and pass real ids with --param.")))
    elif not summary["finished"] and not summary["defects"]:
        result.update(status="NOT_MEASURED", diagnostic=dict(
            code="INCOMPLETE", action="The run stopped early. Raise --timeout or lower --examples."))
    return result
