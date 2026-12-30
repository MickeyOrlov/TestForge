"""Typed project inputs. Only repository templates contribute Java source."""
import json
from pathlib import Path
import re
import textwrap

TEMPLATES = Path(__file__).resolve().parent / "templates"


def spec_text(path, raw):
    if path.suffix.lower() in (".yaml", ".yml"):
        from spec_yaml import convert
        return convert(raw)
    return raw


def validate_cases(cases, base, bundled):
    if not isinstance(cases, list) or not 1 <= len(cases) <= 100:
        raise ValueError("Expected 1..100 HTTP cases")
    ids = set()
    required = {"id", "path", "status", "json"}
    allowed = required | {"method", "queryEnv", "headerEnv"}
    for item in cases:
        if not isinstance(item, dict) or not required <= set(item) <= allowed:
            raise ValueError("Expected id, path, status, json and optional method, queryEnv, headerEnv")
        ident = item["id"]
        if not isinstance(ident, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,60}", ident) or ident in ids:
            raise ValueError("Expected a unique simple HTTP case id")
        ids.add(ident)
        if item.get("method", "GET") not in ("GET", "PUT"):
            raise ValueError("Only GET and explicitly enabled PUT supported")
        validate("path", item["path"], "route", base, bundled)
        validate("status", item["status"], "status", base, bundled)
        validate("headerEnv", item.get("headerEnv", {}), "headerEnv", base, bundled)
        query = item.get("queryEnv", {})
        if not isinstance(query, dict) or not all(
                re.fullmatch(r"[a-zA-Z0-9_.-]+", key) and isinstance(var, str)
                and re.fullmatch(r"TESTFORGE_QUERY_[A-Z0-9_]+", var) for key, var in query.items()):
            raise ValueError("Map query parameters to TESTFORGE_QUERY_*")
        json.dumps(item["json"], allow_nan=False)


def check_put(config):
    if not config["allowPut"] and any(item.get("method") == "PUT" for item in config["cases"]):
        raise ValueError("PUT requires allowPut=true and TESTFORGE_ALLOW_PUT=1 on a disposable service")


def validate(key, value, kind, base, bundled):
    if kind == "httpCases":
        return validate_cases(value, base, bundled)
    if kind == "boolean" and type(value) is bool:
        return
    if kind == "headerEnv" and isinstance(value, dict):
        if (len({name.lower() for name in value}) == len(value) and all(
                re.fullmatch(r"(?i:X-[a-z0-9-]+|Authorization|Accept-Language)", name)
                and isinstance(var, str) and re.fullmatch(r"TESTFORGE_HEADER_[A-Z0-9_]+", var)
                for name, var in value.items())):
            return
        raise ValueError("Use unique X-*, Authorization or Accept-Language headers mapped to TESTFORGE_HEADER_*")
    if kind == "budget" and type(value) is int and 1 <= value <= 200:
        return
    if kind == "params" and isinstance(value, dict) and all(
            k.strip() and isinstance(v, str) and re.fullmatch(r"[a-zA-Z0-9_~-][a-zA-Z0-9_.~-]*", v)
            for k, v in value.items()):
        return
    if (kind == "route" and isinstance(value, str) and re.fullmatch(r"/[a-zA-Z0-9_.~/-]*", value)
            and "//" not in value and not {".", ".."}.intersection(value.split("/"))):
        return
    if kind == "port":
        if type(value) is int and 1 <= value <= 65535:
            return
    elif kind == "status":
        if type(value) is int and 100 <= value <= 599:
            return
    elif kind == "positive":
        if type(value) is int and 0 < value <= 2147483647:
            return
    elif kind == "number":
        if type(value) is int and 0 <= value <= 2147483647:
            return
    elif kind == "list":
        if isinstance(value, list) and value and all(isinstance(v, str) and v.strip() for v in value):
            return
    elif kind == "map":
        if isinstance(value, dict) and value and all(k.strip() and isinstance(v, str) and v.strip() for k, v in value.items()):
            return
    elif isinstance(value, str) and value.strip():
        if kind == "identifier" and re.fullmatch(r"[a-zA-Z_][a-zA-Z_0-9]*", value):
            return
        if kind == "text":
            return
        if kind == "path" and value.startswith("/") and not value.startswith("//") and not set(value) & set("?#\\"):
            return
        if kind in ("file", "openapi"):
            raw = (base / value).read_text(encoding="utf-8")
            if not raw.strip():
                raise ValueError("Empty file for " + key)
            if kind == "openapi":
                raw = spec_text(base / value, raw)
                doc = json.loads(raw)
                bundled(doc)
                if not isinstance(doc, dict) or not str(doc.get("openapi", "")).startswith("3."):
                    raise ValueError("Expected bundled OpenAPI 3 JSON or YAML")
            return raw
    raise ValueError("Invalid " + key + ", expected " + kind)


def load(card, inputs, bundled):
    if "live_config" in inputs and "live" in card and len(inputs) == 1:
        card = card["live"]
        inputs = {"config": inputs["live_config"]}
    if set(inputs) != {"config"}:
        raise ValueError("Supply --config with the fields in show")
    path = Path(inputs["config"])
    config = json.loads(path.read_text(encoding="utf-8"))
    fields = card["fields"]
    if fields.get("cases") == "httpCases" and isinstance(config, dict):
        config.setdefault("allowPut", False)
    if isinstance(config, dict):
        for key, default in (("headerEnv", {}), ("otherHeaderEnv", {}), ("sendUndeclaredHeaders", False)):
            if key in fields:
                config.setdefault(key, default)
    if not isinstance(config, dict) or set(config) != set(fields):
        raise ValueError("Expected exactly " + ", ".join(fields))
    files = {}
    for key, kind in fields.items():
        raw = validate(key, config[key], kind, path.parent, bundled)
        if raw is not None:
            files[key] = raw
            config[key] = key
    if fields.get("cases") == "httpCases":
        check_put(config)
    files["config.json"] = json.dumps(config, indent=2)
    return files


def generate(name, card, out, data, live):
    inputs = out / "inputs"
    inputs.mkdir(mode=0o700)
    for key, content in data.items():
        (inputs / key).write_text(content, encoding="utf-8")
    package = card["package"]
    dest = out / "src/test/java/io/testforge" / package.replace(".", "/")
    dest.mkdir(parents=True, exist_ok=True)
    suffix = ".live.java.in" if live else ".java.in"
    fragment = (TEMPLATES / "project" / (name + suffix)).read_text()
    header, body = fragment.split("// test\n")
    imports = [line for line in header.splitlines() if line.startswith("import ")]
    annotations = [line for line in header.splitlines() if not line.startswith("import ")]
    template = (TEMPLATES / "ProjectTest.java.in").read_text()
    if name == "api-codegen":
        app = out / "src/test/java/io/testforge/smoke/SmokeTestApplication.java"
        app.write_text(app.read_text().replace("class SmokeTestApplication", "public class SmokeTestApplication"))
    param = ("@org.springframework.beans.factory.annotation.Autowired "
             "org.springframework.context.ApplicationContext context")
    template = template.replace("@PARAM@", param if name == "api-codegen" else "")
    source = template.replace("@PACKAGE@", package).replace("@IMPORTS@", "\n".join(imports))
    source = source.replace("@ANNOTATIONS@", "\n".join(annotations)).replace("@BODY@", textwrap.indent(body.rstrip(), "        "))
    (dest / "ProjectTest.java").write_text(source)
