"""Can a second user change or delete the first user's objects?

A deterministic two-user write check. The first user (owner) owns the objects whose ids are supplied;
the second user (other) attempts every documented write on them. The owner reads each object before and
after, so a change is proven, not guessed. Nothing is generated: a write body is the object's own current
state with one string field marked, so it always matches the schema. No JDK. This is the companion of the
read-only `scenario api-explorer access`: that one covers GET, this one covers PUT, PATCH, POST and DELETE.
"""
import json
import os
from pathlib import Path
import re
import urllib.error
import urllib.request

import engine
import fuzz
import project

WRITE_METHODS = ("PUT", "PATCH", "POST", "DELETE")
MARKER = "TESTFORGE-ISOLATION"
# A write the owner can undo least easily runs last, so an earlier probe still sees the object.
ORDER = {"POST": 0, "PATCH": 1, "PUT": 2, "DELETE": 3}


def opener():
    return urllib.request.build_opener(urllib.request.ProxyHandler({}))


def send(method, url, headers, body, timeout):
    """One request. Returns status, decoded text (truncated) and the sent request for the report."""
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(url, data=data, method=method, headers=dict(headers))
    if data is not None:
        request.add_header("Content-Type", "application/json")
    try:
        with opener().open(request, timeout=timeout) as answer:
            return answer.status, answer.read(65536).decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read(8192).decode("utf-8", "replace")
    except (urllib.error.URLError, OSError) as error:
        return None, str(error)


def path_params(operation, shared):
    names = []
    for parameter in operation.get("parameters", []):
        parameter = shared.get(str(parameter.get("$ref", "")).rsplit("/", 1)[-1], parameter)
        if parameter.get("in") == "path":
            names.append(parameter.get("name"))
    return names


def fill(template, params):
    """Replace {name} in a path template with the supplied object ids. Returns None if one is missing."""
    missing = [name for name in re.findall(r"\{([^}]+)\}", template) if name not in params]
    if missing:
        return None
    return re.sub(r"\{([^}]+)\}", lambda m: params[m.group(1)], template)


def plan(doc, params, write):
    """The write operations to probe (all path parameters supplied) and the ones skipped, with the reason."""
    shared = doc.get("components", {}).get("parameters", {})
    probes, skipped, reads = [], {}, {}
    for template, item in doc.get("paths", {}).items():
        if not isinstance(item, dict):
            continue
        for method, operation in item.items():
            method = method.upper()
            if method == "GET" and isinstance(operation, dict):
                reads[template] = True
            if method not in write or not isinstance(operation, dict):
                continue
            label = method + " " + template
            names = path_params(operation, shared)
            if not names:
                skipped[label] = "no object id in the path"
            elif fill(template, params) is None:
                skipped[label] = "no --param for " + ", ".join(n for n in names if n not in params)
            else:
                probes.append(dict(method=method, template=template, path=fill(template, params)))
    for probe in probes:
        probe["read"] = probe["template"] in reads
    probes.sort(key=lambda p: (ORDER[p["method"]], p["template"]))
    return probes, skipped


def attack_body(snapshot):
    """The owner's object with one string field marked, so the write is valid and a change is visible."""
    if not isinstance(snapshot, dict):
        return (snapshot, False)
    body = json.loads(json.dumps(snapshot))
    for key, value in body.items():
        if isinstance(value, str) and key.lower() not in ("id", "uuid", "href", "url", "created_at", "updated_at"):
            body[key] = MARKER
            return (body, True)
    return (body, False)


def verdict(method, other_status, pre, post, marked):
    """What the second user's answer and the owner's before/after snapshot say about isolation."""
    if other_status is None:
        return "error", "the request did not complete"
    if other_status == 401:
        return "not proven", "401: the second user's credentials were not accepted at all"
    if other_status in (403, 404, 405):
        return "denied", str(other_status) + ": the write was refused"
    if other_status in (400, 422):
        return "not proven", str(other_status) + ": the body or input was rejected, not the identity"
    if other_status >= 500:
        return "error", str(other_status) + ": the service failed on the write"
    if not 200 <= other_status < 300:
        return "not proven", "status " + str(other_status)
    # A 2xx on another user's object.
    if method == "DELETE":
        if post == "gone":
            return "open", "the second user deleted the first user's object (" + str(other_status) + ", then 404)"
        if post == "present":
            return "open", "the service accepted the delete (" + str(other_status) + "), the object still reads"
        return "open", "the service accepted the delete (" + str(other_status) + ")"
    if marked and post == "changed":
        return "open", "the second user changed the first user's object (" + str(other_status) + ", the field was overwritten)"
    return "open", "the service accepted the write (" + str(other_status) + ")"


def headers_from(env_map, who):
    missing = [var for var in env_map.values() if not os.getenv(var)]
    if missing:
        raise ValueError("Set " + ", ".join(missing) + " to the whole header value of the " + who + " user")
    return {name: os.getenv(var) for name, var in env_map.items()}


def run(port, out, spec=None, base=None, owner=None, other=None, params=None, write=False, timeout=30):
    project.validate("port", port, "port", None, None)
    owner, other, params = owner or {}, other or {}, params or {}
    project.validate("owner", owner, "headerEnv", None, None)
    project.validate("other", other, "headerEnv", None, None)
    project.validate("param", params, "params", None, None)
    if not owner or not other:
        raise ValueError("Give both --owner and --other header mappings")
    owner_headers, other_headers = headers_from(owner, "owner"), headers_from(other, "second")
    if not 1 <= timeout <= 3600:
        raise ValueError("Expected 1..3600 seconds")
    methods = WRITE_METHODS if write else ()
    out = Path(out).absolute()
    if out.exists() or out.is_symlink():
        raise ValueError("Choose a fresh output directory to preserve previous results")
    doc = fuzz.document(spec, port)
    if base is None:
        servers = doc.get("servers") or [{}]
        base = urlparse_path(servers[0].get("url", "")) if isinstance(servers[0], dict) else ""
    base = "/" + base.strip("/")
    project.validate("base-path", base, "route", None, None)
    root = "http://127.0.0.1:" + str(port) + base.rstrip("/")
    probes, skipped = plan(doc, params, WRITE_METHODS)
    if not probes:
        raise ValueError("No write operation has all its object ids supplied. Pass --param name=id for the owner's objects")
    out.mkdir(parents=True, mode=0o700)
    (out / ".gitignore").write_text("*\n")
    if not write:
        order = [p["method"] + " " + p["path"] for p in probes]
        result = dict(status="PLAN", wrote=False, probes=order, notSent={r: list(skipped.values()).count(r)
                      for r in sorted(set(skipped.values()))},
                      action="These writes would be sent as the second user. Add --write on a disposable service to run them.")
        (out / "plan.json").write_text(json.dumps(result, indent=2))
        return result
    other_authenticated = False
    results = []
    for probe in probes:
        url, method = root + probe["path"], probe["method"]
        pre = pre_text = None
        if probe["read"]:
            status, pre_text = send("GET", url, owner_headers, None, timeout)
            if status and 200 <= status < 300:
                try:
                    pre = json.loads(pre_text)
                except ValueError:
                    pre = None
        body, marked = (None, False)
        if method in ("PUT", "PATCH"):
            if pre is not None:
                body, marked = attack_body(pre)
            else:
                body, marked = request_example(doc, probe["template"], method), False
                if body is None:
                    results.append(dict(probe, access="not proven",
                                        why="PUT/PATCH with no readable object and no example body in the spec"))
                    continue
        other_status, _ = send(method, url, other_headers, body, timeout)
        if other_status is not None and other_status != 401:
            other_authenticated = True
        post = None
        if probe["read"]:
            status, post_text = send("GET", url, owner_headers, None, timeout)
            if method == "DELETE":
                post = "gone" if status == 404 else "present" if status and 200 <= status < 300 else None
            elif status and 200 <= status < 300:
                post = "changed" if marked and MARKER in post_text else "same"
        access, why = verdict(method, other_status, pre, post, marked)
        results.append(dict(probe, access=access, why=why,
                            example=curl(method, url, other, body)))
    report = write_report(out, root, results, skipped, other_authenticated)
    return report


def request_example(doc, template, method):
    """A documented example body for a PUT/PATCH when the object cannot be read first."""
    shared = doc.get("components", {}).get("requestBodies", {})
    operation = doc.get("paths", {}).get(template, {}).get(method.lower(), {})
    body = operation.get("requestBody", {})
    body = shared.get(str(body.get("$ref", "")).rsplit("/", 1)[-1], body)
    media = (body.get("content", {}) or {}).get("application/json", {})
    if "example" in media:
        return media["example"]
    examples = media.get("examples") or {}
    for value in examples.values():
        if isinstance(value, dict) and "value" in value:
            return value["value"]
    schema = media.get("schema") or {}
    if "example" in schema:
        return schema["example"]
    return None


def urlparse_path(url):
    import urllib.parse
    return urllib.parse.urlparse(str(url)).path


def curl(method, url, other, body):
    names = {name.lower(): var for name, var in other.items()}
    parts = ["curl -i -X " + method] + ['-H "' + name + ": $" + var + '"' for name, var in other.items()]
    if body is not None:
        parts.append("-H " + fuzz.shell("Content-Type: application/json"))
        text = json.dumps(body)
        parts.append("--data-raw " + fuzz.shell(text) if len(text) <= 2000 else "# body omitted")
    return " ".join(parts + [fuzz.shell(url)])


def write_report(out, root, results, skipped, other_authenticated):
    opened = [r for r in results if r["access"] == "open"]
    denied = [r for r in results if r["access"] == "denied"]
    not_proven = [r for r in results if r["access"] == "not proven"]
    errored = [r for r in results if r["access"] == "error"]
    lines = ["# Second-user write check on " + root, "",
             "The second user attempted " + str(len(results)) + " writes on the first user's objects.", ""]
    if opened:
        lines += ["## Objects the second user could change or delete", ""]
        for r in opened:
            lines += ["### `" + r["method"] + " " + r["path"] + "`", "", r["why"], "", "```sh", r["example"], "```", ""]
    else:
        lines += ["No write by the second user succeeded on the first user's objects.", ""]
    if denied:
        lines += ["## Refused (good)", ""] + ["- `" + r["method"] + " " + r["path"] + "` — " + r["why"] for r in denied] + [""]
    if not_proven:
        lines += ["## Not proven", ""] + ["- `" + r["method"] + " " + r["path"] + "` — " + r["why"] for r in not_proven] + [""]
    if errored:
        lines += ["## Not executed cleanly", ""] + ["- `" + r["method"] + " " + r["path"] + "` — " + r["why"] for r in errored] + [""]
    if skipped:
        lines += ["## Not probed", ""]
        for reason in sorted(set(skipped.values())):
            labels = [k for k, v in skipped.items() if v == reason]
            lines += ["- " + reason + ": " + ", ".join("`" + x + "`" for x in labels)]
        lines.append("")
    if not other_authenticated:
        lines += ["## Warning", "", "The second user got 401 on every request. The credentials were not accepted, so nothing was proven.", ""]
    (out / "report.md").write_text("\n".join(lines))
    (out / "report.json").write_text(json.dumps(dict(target=root, results=results,
        notProbed={r: [k for k, v in skipped.items() if v == r] for r in sorted(set(skipped.values()))},
        otherAuthenticated=other_authenticated), indent=2))
    status = ("FAILED" if opened else
              "NOT_MEASURED" if not other_authenticated or (not denied and not opened) else "PASSED")
    result = dict(status=status, wrote=True, target=root, probed=len(results),
                  open=[dict(operation=r["method"] + " " + r["path"], why=r["why"], example=r["example"]) for r in opened],
                  denied=[r["method"] + " " + r["path"] for r in denied],
                  notProven=[r["method"] + " " + r["path"] for r in not_proven],
                  report=str(out / "report.md"))
    if not other_authenticated:
        result["diagnostic"] = dict(code="AUTH_REJECTED",
                                    action="The second user got 401 everywhere. Check its --other header values.")
    elif status == "NOT_MEASURED":
        result["diagnostic"] = dict(code="NOTHING_REFUSED",
                                    action="No write was clearly refused or accepted. Check --param ids and that the owner can read them.")
    return result
