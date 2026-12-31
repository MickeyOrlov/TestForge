"""Ordered project checks. Inputs are explicit and resolved relative to the plan file."""
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

import engine
import managed


def parse(path):
    doc = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict) or set(doc) != {"steps"} or not isinstance(doc["steps"], list) or not doc["steps"]:
        raise ValueError("Expected a nonempty steps array")
    result = {}
    for step in doc["steps"]:
        if not isinstance(step, dict) or set(step) - {"id", "recipe", "inputs", "from"}:
            raise ValueError("Unexpected step fields")
        name, inputs = step.get("recipe"), step.get("inputs")
        ident = step.get("id", name)
        if not isinstance(ident, str) or not re.fullmatch("[a-z][a-z0-9-]{0,62}", ident) or ident in result:
            raise ValueError("Expected a unique step id")
        if "from" in step:
            sources = step["from"]
            if (name != "quality" or "inputs" in step or not isinstance(sources, list) or not sources
                    or any(not isinstance(key, str) or key not in result for key in sources)
                    or len(set(sources)) != len(sources)):
                raise ValueError("quality.from requires distinct preceding step ids")
            result[ident] = (name, {"from": sources})
            continue
        if not isinstance(name, str) or name not in engine.CARDS or not isinstance(inputs, dict) or not inputs:
            raise ValueError("Expected recipe and explicit project inputs for " + ident)
        args = dict(inputs)
        for key in args:
            if key not in ("port", "path"):
                if not isinstance(args[key], str):
                    raise ValueError("Expected file path for " + key)
                args[key] = path.parent / args[key]
        try:
            engine.inputs_for(name, args)
        except (OSError, ValueError, KeyError) as exc:
            error = FileNotFoundError if isinstance(exc, FileNotFoundError) else ValueError
            raise error(f"Step {ident} ({name}): {exc}") from exc
        result[ident] = (name, args)
    return result


def quality_inputs(root, ids, completed):
    # Feed the existing quality recipe only the selected steps from this invocation.
    suite = ET.Element("testsuite", name="TestForgePipeline", failures="0", errors="0", skipped="0")
    for ident in ids:
        count = len(suite)
        for xml in completed[ident]["junit"]:
            for case in ET.parse(xml).getroot().findall("testcase"):
                if case.find("skipped") is None:
                    ET.SubElement(suite, "testcase", classname=ident + "." + case.get("classname", ""),
                                  name=case.get("name", ident), time=case.get("time", "0"))
        if len(suite) == count:
            raise ValueError("No executed tests for " + ident)
    suite.set("tests", str(len(suite)))
    (root / "results.xml").write_bytes(ET.tostring(suite))
    config = root / "quality.json"
    config.write_text(json.dumps({"junit": "results.xml", "minTests": len(ids)}))
    return {"config": config}


def quality_reports(ids, completed):
    """Import only known producer formats from the selected, successful steps."""
    reports = []
    for ident in ids:
        result = completed[ident]
        recipe = result["recipe"]
        root = Path(result["output"])
        project = root / "build/project"

        def add(category, filename, data):
            reports.append(("module-" + recipe, category, filename, data))

        if recipe == "api-explorer":
            for category in ("contract-guard", "api-coverage"):
                path = project / (category + ".json")
                if path.is_file():
                    add(category, path.name, json.loads(path.read_text()))
        elif recipe == "contract-monitor":
            diff = json.loads((project / "diff.json").read_text())
            if diff["baselinePresent"]:
                changed = any(diff[key] for key in ("added", "removed", "changed"))
                add(recipe, "report.json", {"cases": [{"name": ident, "failed": changed}]})
        elif recipe == "db-contract":
            changes = json.loads((project / "changes.json").read_text())
            if changes == []:
                add(recipe, "report.json", {"changes": changes})
        elif recipe == "load":
            # The consumer has already asserted the thresholds and latency budget.
            metrics = json.loads((project / "metrics.json").read_text())
            add("load", "report.json", dict(formatVersion=1, runId=ident, outcome="PASSED",
                                            metrics=metrics, detail="Validated saved k6 summary"))
        elif recipe == "security":
            passive = json.loads((project / "passive.json").read_text())
            passive["measured"] = any(row["status"] == "measured" for row in passive["coverage"])
            add("security", "security-findings.json", passive)
        elif recipe == "flow":
            edges = json.loads((root / "inputs/config.json").read_text())["edges"]
            actual = json.loads((project / "path.json").read_text())
            transitions = [a + " -> " + b for a, b in edges.items()]
            taken = [a + " -> " + b for a, b in zip(actual, actual[1:])]
            add("flow-coverage", "flow-coverage.json", {"flows": [
                dict(flow=ident, declared=len(transitions), transitions=transitions, taken=taken)]})
    return reports


def pipeline(path, out, plan_only=False, offline=False, update=False):
    steps = parse(Path(path).resolve())
    out = Path(out).absolute()
    if plan_only:
        return dict(status="PLAN", steps=[dict(id=k, recipe=n, modules=engine.modules(n), live="live_config" in args)
                                          for k, (n, args) in steps.items()])
    marker = out / "pipeline.json"
    if update:
        if out.is_symlink() or marker.is_symlink() or not marker.is_file():
            raise ValueError("Expected a managed pipeline")
        previous = json.loads(marker.read_text())
        if previous.get("format") != 1 or previous.get("ids") != list(steps):
            raise ValueError("Step list changed. Choose a new output directory")
        for ident, (name, inputs) in steps.items():
            if not (out / ident).exists():
                continue
            record = managed.read(out / ident)
            if record["recipe"] != name or record["live"] != ("live_config" in inputs):
                raise ValueError("Changed recipe or mode for " + ident)
    else:
        out.mkdir(parents=True, exist_ok=False, mode=0o700)
    summary = dict(format=1, status="RUNNING", ids=list(steps), steps=[], report=str(marker), executed=0)
    managed.commit(marker, json.dumps(summary, indent=2).encode())
    completed = {}
    for ident, (name, inputs) in steps.items():
        try:
            with tempfile.TemporaryDirectory() as tmp:
                reports = None
                if "from" in inputs:
                    reports = quality_reports(inputs["from"], completed)
                    inputs = quality_inputs(Path(tmp), inputs["from"], completed)
                result = engine.execute("run", name, out / ident, inputs, offline, update and (out / ident).exists(), reports)
                completed[ident] = result
        except (ValueError, KeyError, OSError) as exc:
            result = dict(status="ERROR", detail=str(exc))
        summary["steps"].append(dict(id=ident, **result))
        summary["executed"] += result.get("executed", 0)
        if result["status"] != "PASSED":
            summary.update(status="FAILED", stoppedAt=ident, skipped=list(steps)[len(summary["steps"]):])
            if "diagnostic" in result:
                summary["diagnostic"] = result["diagnostic"]
            break
    else:
        summary["status"] = "PASSED"
    managed.commit(marker, json.dumps(summary, indent=2).encode())
    return summary


def ci(offline=False, quick=False):
    """Call the same entry points as CI with no remote build or publishing step."""
    flag = ["--offline"] if offline else []
    checks = [
        ("engine", [sys.executable, "tools/recipes/test_engine.py"]),
        ("workflow", [sys.executable, "tools/recipes/test_workflow.py"]),
        ("scenarios", [sys.executable, "tools/recipes/test_scenarios.py"]),
        ("fuzz", [sys.executable, "tools/recipes/test_fuzz.py"]),
        ("isolation", [sys.executable, "tools/recipes/test_isolation.py"]),
        ("build", ["./gradlew", "build", "--max-workers=4", "--console=plain", *flag]),
        ("integration", [sys.executable, "tools/recipes/workflow_acceptance.py", *flag]),
    ]
    if not quick:
        checks.extend([
            ("demos", [sys.executable, "tools/recipes/acceptance.py", *flag]),
            ("projects", [sys.executable, "tools/recipes/project_acceptance.py", *flag]),
            ("variants", [sys.executable, "tools/recipes/scenario_acceptance.py", "--execute",
                          "--variants-only", *flag]),
        ])
    parent = engine.ROOT / "build/recipe-ci"
    parent.mkdir(parents=True, exist_ok=True)
    logs = Path(tempfile.mkdtemp(dir=parent))
    stages = []
    for name, command in checks:
        log = logs / (name + ".log")
        with log.open("w") as stream:
            status = subprocess.run(command, cwd=engine.ROOT, stdout=stream, stderr=subprocess.STDOUT).returncode
        stages.append(dict(stage=name, exitCode=status, log=str(log)))
        if status:
            break
    return dict(status="FAILED" if status else "PASSED", quick=quick, stages=stages)
