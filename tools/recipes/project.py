"""Typed project inputs. Only repository templates contribute Java source."""
import json
from pathlib import Path
import re
import textwrap

TEMPLATES = Path(__file__).resolve().parent / "templates"


def validate(key, value, kind, base, bundled):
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
                doc = json.loads(raw)
                bundled(doc)
                if not isinstance(doc, dict) or not str(doc.get("openapi", "")).startswith("3."):
                    raise ValueError("Expected bundled OpenAPI 3 JSON")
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
    if not isinstance(config, dict) or set(config) != set(fields):
        raise ValueError("Expected exactly " + ", ".join(fields))
    files = {}
    for key, kind in fields.items():
        raw = validate(key, config[key], kind, path.parent, bundled)
        if raw is not None:
            files[key] = raw
            config[key] = key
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
