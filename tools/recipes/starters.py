"""Generate editable project inputs without running code or inspecting a project."""
import json
from pathlib import Path

import engine

# These cards take individual arguments instead of a JSON configuration.
DIRECT = {
    "http": {"port": 8080, "path": "/health"},
    "contract": {"schema": "schema.json", "payload": "payload.json"},
    "api-discovery": {"spec": "openapi.json"},
}


def draft(name, live=False, variant=None):
    card = engine.CARDS[name]
    if live:
        if "live" not in card:
            raise ValueError("No live mode for " + name)
        card = card["live"]
    if name == "http" and variant == "json":
        card = card["json"]
    elif name in DIRECT:
        return DIRECT[name].copy(), {}, [v for k, v in DIRECT[name].items() if k in ("spec", "schema", "payload")]
    filename = name + (".live.json" if live else ".json")
    sample = card["sample"].copy()
    required = []
    for field, kind in card["fields"].items():
        if kind == "openapi":
            sample[field] = "openapi.json"
        elif kind == "file" and field in ("records", "body"):
            sample[field] = name + "-" + sample[field]
        if kind in ("file", "openapi"):
            required.append(sample[field])
    return {"live_config" if live else "config": filename}, {filename: sample}, required


def enrich(hit, live=False, variant=None):
    name = hit["id"]
    args, files, required = draft(name, live, variant)
    if live:
        hit["goal"] = engine.CARDS[name]["live"]["goal"]
    if name == "api-explorer":
        hit["livePlan"] = ["init", name, "--live", name, "--gate", "--out", "qa-api"]
    hit["scenarios"] = ["scenario", name]
    hit.pop("next")
    hit.pop("inputs")
    if files:
        hit["templates"] = files
    if required:
        hit["supply"] = required
    usage = (engine.CARDS[name]["live"].get("usage") if live else engine.CARDS[name].get("usage"))
    if name == "http" and variant == "json":
        hit["goal"] = engine.CARDS[name]["json"]["goal"]
        usage = engine.CARDS[name]["json"]["usage"]
    if usage:
        hit["usage"] = usage
    argv = ["run", name]
    for key, value in args.items():
        argv.extend(["--" + key.replace("_", "-"), str(value)])
    hit["argv"] = argv + ["--out", "qa-" + name]


def initialize(names, out, gate=False, live=()):
    if len(set(names)) != len(names):
        raise ValueError("Choose each recipe once")
    if not set(live) <= set(names):
        raise ValueError("Include each live recipe in the step list")
    if gate and "quality" in names:
        raise ValueError("Use either --gate or a quality step with a saved report")
    steps, files, supply, notes = [], {}, [], {}
    for name in names:
        args, templates, required = draft(name, name in live)
        steps.append(dict(recipe=name, inputs=args))
        files.update(templates)
        supply.extend(required)
        card = engine.CARDS[name]
        notes[name] = card["live"]["goal"] if name in live else card.get("usage", card["goal"])
    if gate:
        steps.append({"recipe": "quality", "from": names})
    files["forge-plan.json"] = {"steps": steps}
    return write_draft(out, files, supply, notes)


def write_draft(out, files, supply, notes):
    root = Path(out)
    root.mkdir(mode=0o700, parents=True, exist_ok=False)
    for filename, content in files.items():
        with (root / filename).open("x", encoding="utf-8") as handle:
            json.dump(content, handle, indent=2)
            handle.write("\n")
    argv = ["pipeline", str(root / "forge-plan.json")]
    return dict(status="DRAFT", edit=list(files), directory=str(root), supply=sorted(set(supply)),
                notes=notes, validate=argv + ["--plan"], run=argv + ["--out", str(root / "results")])
