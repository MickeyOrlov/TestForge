"""Portable consumer builds for trusted local projects. No runtime pip dependencies."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET

import project

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CARDS = json.loads((HERE / "catalog.json").read_text())
SMOKE = ROOT / "smoke-tests/library-consumer/src/test"
PACKAGE = Path("java/io/testforge/smoke")


def doctor():
    home = os.environ.get("JAVA_HOME")
    java = str(Path(home) / "bin/java") if home else shutil.which("java")
    version = ""
    if java and os.access(java, os.X_OK):
        version = subprocess.run([java, "-version"], capture_output=True, text=True).stderr
    match = re.search(r'version "(\d+)', version)
    major = int(match[1]) if match else 0
    ready = major >= 17 and os.access(ROOT / "gradlew", os.X_OK)
    return dict(status="READY" if ready else "BLOCKED", java=major, toolchain=21,
                wrapper=str(ROOT / "gradlew"), scope="Gradle launcher only")


def modules(name):
    # Mirror the public project edges of this checkout. Only selected artifacts are published.
    ordered = []

    def visit(module):
        if module in ordered:
            return
        ordered.append(module)
        build = (ROOT / module / "build.gradle").read_text()
        for dep in re.findall(r'^\s*(?:api|implementation) project\(":([\w-]+)"\)', build, re.M):
            visit(dep)

    visit("module-" + name)
    return ordered


def bundled(value):
    if isinstance(value, dict):
        for key, child in value.items():
            if key in ("$ref", "$dynamicRef", "$recursiveRef") and not str(child).startswith("#"):
                raise ValueError("Bundle external references before importing")
            bundled(child)
    elif isinstance(value, list):
        for item in value:
            bundled(item)


def inputs_for(name, inputs):
    fields = set(CARDS[name]["inputs"])
    if not inputs:
        return {}
    if "fields" in CARDS[name]:
        return project.load(CARDS[name], inputs, bundled)
    if name == "http" and set(inputs) <= fields:
        port = inputs.get("port")
        path = inputs.get("path", "/health")
        if (type(port) is not int or not 1 <= port <= 65535
                or not re.fullmatch(r"/[A-Za-z0-9._~/-]*", path)
                or "//" in path or ".." in path.split("/")):
            raise ValueError("Expected port 1..65535 and a simple absolute path")
        return {"port": str(port), "path": path}
    if set(inputs) != fields:
        raise ValueError("Expected inputs: " + ", ".join(sorted(fields)))
    data = {}
    for key, filename in inputs.items():
        raw = Path(filename).read_text(encoding="utf-8")
        if key != "payload":
            obj = json.loads(raw)
            bundled(obj)
            if not isinstance(obj, dict) or not obj:
                raise ValueError("Expected a nonempty JSON object")
            if key == "spec" and not str(obj.get("openapi", "")).startswith("3."):
                raise ValueError("Expected OpenAPI 3 JSON")
        data[key] = raw
    return data


def render(template, **values):
    text = (HERE / "templates" / (template + ".in")).read_text()
    for key, value in values.items():
        text = text.replace("@" + key + "@", value)
    return text


def generate(name, out, data, versions, live=False):
    test = out / "src/test"
    java = test / PACKAGE
    resources = test / "resources"
    java.mkdir(parents=True)
    resources.mkdir()
    extra = ""
    if name in ("http", "api-discovery") or (data and name in ("contract", "api-codegen")):
        shutil.copy(SMOKE / PACKAGE / "SmokeTestApplication.java", java)
    if data and "fields" in CARDS[name]:
        project.generate(name, CARDS[name], out, data, live)
    elif name == "http":
        if data:
            (java / "LocalHttpTest.java").write_text(render("LocalHttpTest.java", PORT=data["port"], PATH=data["path"]))
        else:
            shutil.copy(SMOKE / PACKAGE / "LibraryConsumerSmokeTest.java", java)
            extra = "testImplementation 'org.wiremock:wiremock-standalone:" + versions["wiremock"] + "'"
    elif name == "api-discovery":
        spec = "project.json" if data else "demo.yaml"
        if data:
            (resources / spec).write_text(data["spec"])
        else:
            shutil.copy(SMOKE / "resources/openapi/demo-api.yaml", resources / spec)
        (java / "CatalogTest.java").write_text(render("CatalogTest.java", SPEC=spec))
    elif name == "contract" and data:
        for key, raw in data.items():
            (resources / (key + ".json")).write_text(raw)
        (java / "PayloadTest.java").write_text(render("PayloadTest.java"))
    else:
        fixture = Path(CARDS[name]["fixture"])
        dest = test / fixture.relative_to("module-" + name + "/src/test")
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(ROOT / fixture, dest)
        for relative in CARDS[name].get("support", []):
            target = test / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / ("module-" + name) / "src/test" / relative, target)
        if name == "security-audit":
            extra = "testImplementation 'com.networknt:json-schema-validator:" + versions["json-schema-validator"] + "'"
    if name == "auth":
        extra = "testImplementation 'io.rest-assured:rest-assured:" + versions["rest-assured"] + "'"
    if name == "db":
        driver = "org.postgresql:postgresql" if live else "com.h2database:h2"
        extra = "testImplementation 'org.springframework.boot:spring-boot-starter-jdbc'\n    testRuntimeOnly '" + driver + "'"
    build = render("build.gradle", MODULE="module-" + name, VERSION=versions["testforge"],
                   BOOT=versions["spring-boot"], EXTRA=extra)
    (out / "build.gradle").write_text(build)
    (out / "settings.gradle").write_text("rootProject.name = 'qa-" + name + "'\n")
    (out / "gradle.properties").write_text("forgeRepo=.local-maven\n")
    (out / ".gitignore").write_text("build/\n.gradle/\n.local-maven/\n*.log\ninputs/\nsrc/test/resources/*.json\n")


def artifacts(out):
    directory = out / "build/project"
    if not directory.is_dir():
        return {}
    files = [str(p) for p in sorted(directory.rglob("*")) if p.is_file() and p.suffix != ".class"]
    return dict(artifactRoot=str(directory), artifactCount=len(files), artifacts=files[:20])


def verdict(out, plan):
    suites = sorted((out / "build/test-results/test").glob("TEST-*.xml"))
    counts = [ET.parse(p).getroot().attrib for p in suites]
    ran = sum(int(c["tests"]) - int(c["skipped"]) for c in counts)
    evidence = dict(executed=ran, junit=[str(p) for p in suites])
    if any(int(c["failures"]) or int(c["errors"]) for c in counts):
        return dict(plan, **evidence, status="FAILED")
    if ran < 1:
        return dict(plan, **evidence, status="NOT_MEASURED")
    if plan["recipe"] == "api-discovery":
        report = out / "build/api-discovery/current/report.json"
        if not report.is_file():
            return dict(plan, **evidence, status="NOT_MEASURED")
        doc = json.loads(report.read_text())
        evidence.update(report=str(report), operations=sum(s["endpoints"] for s in doc["specs"]))
        if not doc["enabled"] or not evidence["operations"]:
            return dict(plan, **evidence, status="NOT_MEASURED")
        if not doc["healthy"]:
            return dict(plan, **evidence, status="FAILED")
    evidence.update(artifacts(out))
    return dict(plan, **evidence, status="PASSED" if plan["mode"] == "project" else "DEMO_PASSED")


def execute(action, name, out, inputs, offline=False):
    if name not in CARDS:
        raise ValueError("Unknown recipe")
    data = inputs_for(name, inputs)
    out = Path(out).absolute()
    if out.exists() or out.is_symlink():
        raise ValueError("Choose a fresh output directory to preserve previous edits")
    plan = dict(recipe=name, modules=modules(name), output=str(out), mode="project" if data else "demo")
    live = "live_config" in inputs
    if data:
        card = CARDS[name]["live"] if live else CARDS[name]
        plan["check"] = card["goal"]
    if action == "plan":
        return dict(plan, status="PLAN")
    if action not in ("prepare", "run"):
        raise ValueError("Unknown action")
    if doctor()["status"] != "READY":
        return dict(plan, status="BLOCKED", stage="doctor")
    versions = dict(re.findall(r'^([a-z-]+)\s*=\s*"([\w.+-]+)"',
                               (ROOT / "gradle/libs.versions.toml").read_text(), re.M))
    out.mkdir(parents=True, exist_ok=False)
    generate(name, out, data, versions, live)
    gradle = [str(ROOT / "gradlew"), "--console=plain"] + (["--offline"] if offline else [])
    tasks = [":" + m + ":publishMavenJavaPublicationToTestForgeRepository" for m in plan["modules"]]
    tasks += ["-PtestforgeRepositoryUrl=" + (out / ".local-maven").as_uri(),
              "-PtestforgeGroup=io.testforge", "-PtestforgeVersion=" + versions["testforge"]]
    commands = [("publish-local", ROOT, tasks)]
    if action == "run":
        commands.append(("test", out, ["test", "--rerun-tasks"]))
    log = out / "gradle.log"
    with log.open("w") as stream:
        for stage, directory, args in commands:
            result = subprocess.run(gradle + args, cwd=directory, stdout=stream, stderr=subprocess.STDOUT)
            if result.returncode:
                evidence = out / "build/test-results/test"
                return dict(plan, status="FAILED", stage=stage, log=str(log),
                            junit=[str(p) for p in sorted(evidence.glob("TEST-*.xml"))], **artifacts(out))
    return dict(plan, status="PREPARED") if action == "prepare" else verdict(out, plan)
