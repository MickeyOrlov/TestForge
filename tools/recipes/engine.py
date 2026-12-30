"""Portable consumer builds for trusted local projects. No runtime pip dependencies."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

import project
import managed
import feedback

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CARDS = json.loads((HERE / "catalog.json").read_text())
SMOKE = ROOT / "smoke-tests/library-consumer/src/test"
PACKAGE = Path("java/io/testforge/smoke")


def launcher():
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
    if name == "http" and set(inputs) == {"config"}:
        return project.load(CARDS[name]["json"], inputs, bundled)
    if name == "http" and set(inputs) <= fields:
        port = inputs.get("port")
        path = inputs.get("path", "/health")
        if (type(port) is not int or not 1 <= port <= 65535
                or not isinstance(path, str) or not re.fullmatch(r"/[A-Za-z0-9._~/-]*", path)
                or "//" in path or ".." in path.split("/")):
            raise ValueError("Expected port 1..65535 and a simple absolute path")
        return {"port": str(port), "path": path}
    if set(inputs) != fields:
        raise ValueError("Expected inputs: " + ", ".join(sorted(fields)))
    data = {}
    for key, filename in inputs.items():
        raw = Path(filename).read_text(encoding="utf-8")
        if key == "spec":
            raw = project.spec_text(Path(filename), raw)
        if key != "payload":
            obj = json.loads(raw)
            bundled(obj)
            if not isinstance(obj, dict) or not obj:
                raise ValueError("Expected a nonempty JSON object")
            if key == "spec" and not str(obj.get("openapi", "")).startswith("3."):
                raise ValueError("Expected OpenAPI 3 JSON or YAML")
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
        if "config.json" in data:
            (out / "inputs").mkdir(mode=0o700)
            (out / "inputs/config.json").write_text(data["config.json"])
            port = json.loads(data["config.json"])["port"]
            (java / "HttpJsonTest.java").write_text(render("HttpJsonTest.java", PORT=str(port)))
        elif data:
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
    (out / ".gitignore").write_text("build/\n.gradle/\n.local-maven/\n*.log\n.testforge.json\ninputs/\nsrc/test/resources/*.json\n")


def artifacts(out):
    directory = out / "build/project"
    if not directory.is_dir():
        return {}
    files = [str(p) for p in sorted(directory.rglob("*")) if p.is_file() and p.suffix != ".class"]
    return dict(artifactRoot=str(directory), artifactCount=len(files), artifacts=files[:20])


def junit_evidence(suites):
    counts = [ET.parse(p).getroot().attrib for p in suites]
    ran = sum(int(c["tests"]) - int(c["skipped"]) for c in counts)
    return counts, dict(executed=ran, junit=[str(p) for p in suites])


def verdict(out, plan):
    suites = sorted((out / "build/test-results/test").glob("TEST-*.xml"))
    counts, evidence = junit_evidence(suites)
    ran = evidence["executed"]
    if any(int(c["failures"]) or int(c["errors"]) for c in counts):
        return dict(plan, **evidence, status="FAILED",
                    diagnostic=feedback.failure(plan["recipe"], "test", out, suites))
    if ran < 1:
        return dict(plan, **evidence, status="NOT_MEASURED",
                    diagnostic=dict(code="NO_TESTS", action="Check test selection and skipped JUnit cases."))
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
    if plan["recipe"] == "api-explorer" and (out / "build/project/live.json").is_file():
        live = json.loads((out / "build/project/live.json").read_text())
        evidence["get"] = {k: len(live[k]) for k in ("checked", "failed", "skipped")}
        evidence.update(feedback.live_facts(live))
    if plan["recipe"] == "quality":
        report = out / "build/project/quality.json"
        if report.is_file():
            metrics = json.loads(report.read_text())
            evidence["quality"] = dict(overall=metrics["overall"], measured=metrics["measured"],
                                       gate=metrics["gate"]["verdict"], report=str(report))
    evidence.update(artifacts(out))
    return dict(plan, **evidence, status="PASSED" if plan["mode"] == "project" else "DEMO_PASSED")


def execute(action, name, out, inputs, offline=False, update=False, reports=None):
    if name not in CARDS:
        raise ValueError("Unknown recipe")
    data = inputs_for(name, inputs)
    out = Path(out).absolute()
    if (out.exists() or out.is_symlink()) and not update:
        raise ValueError("Choose a fresh output directory to preserve previous edits")
    plan = dict(recipe=name, modules=modules(name), output=str(out), mode="project" if data else "demo")
    live = "live_config" in inputs
    http_json = name == "http" and "config" in inputs
    if data:
        card = CARDS[name]
        if live or http_json:
            card = card["live" if live else "json"]
        plan["check"] = card["goal"]
    if action == "plan":
        return dict(plan, status="PLAN")
    if action not in ("prepare", "run"):
        raise ValueError("Unknown action")
    if launcher()["status"] != "READY":
        return dict(plan, status="BLOCKED", stage="doctor",
                    diagnostic=dict(code="ENVIRONMENT", action="Run forge doctor " + name))
    versions = library_versions()
    identity = dict(recipe=name, mode=plan["mode"], live=live)

    if http_json:
        identity["variant"] = "json"

    def materialize(stage):
        generate(name, stage, data, versions, live)
        if reports:
            root = stage / "inputs/reports/pipeline"
            root.mkdir(parents=True)
            artifacts = []
            for index, (source, category, filename, content) in enumerate(reports):
                path = str(index) + ".json"
                (root / path).write_text(json.dumps(content))
                artifacts.append(dict(source=source, category=category, name=filename, path=path))
            (root / "manifest.json").write_text(json.dumps(dict(runId="pipeline", artifacts=artifacts)))
    changes = managed.sync(out, identity, materialize, update)
    plan["updatedFiles"] = len(changes)
    commands = [publication(out, plan["modules"], versions["testforge"])]
    if action == "run":
        commands.append(("test", out, ["test", "--rerun"]))
    return build(out, plan, commands, offline, action == "prepare")


def library_versions():
    catalog = (ROOT / "gradle/libs.versions.toml").read_text()
    return dict(re.findall(r'^([a-z-]+)\s*=\s*"([\w.+-]+)"', catalog, re.M))


def publication(out, selected, version):
    if (out / ".local-maven").is_symlink():
        raise ValueError("Refusing linked recipe repository")
    tasks = [":" + m + ":publishMavenJavaPublicationToTestForgeRepository" for m in selected]
    tasks += ["-PtestforgeRepositoryUrl=" + (out / ".local-maven").as_uri(),
              "-PtestforgeGroup=io.testforge", "-PtestforgeVersion=" + version]
    return ("publish-local", ROOT, tasks + ["-PtestforgeRecipeBinariesOnly=true", "--configure-on-demand"])


def has_libraries(out, selected, version):
    repo = out / ".local-maven" / "io/testforge"
    for module in selected:
        folder = repo / module / version
        if version.endswith("-SNAPSHOT") and not (folder / "maven-metadata.xml").is_file():
            return False
        if not any(folder.glob("*.pom")) or not any(
                p.is_file() and not p.name.endswith(("-sources.jar", "-javadoc.jar"))
                for p in folder.glob("*.jar")):
            return False
    return True


def rerun(out, offline=False):
    out = Path(out).absolute()
    record = managed.read(out)
    name = record["recipe"]
    card = CARDS[name]["live"] if record["live"] else CARDS[name]
    plan = dict(recipe=name, mode=record["mode"], modules=modules(name), output=str(out))
    if name == "http" and record.get("variant") == "json":
        card = card["json"]
    if plan["mode"] == "project":
        plan["check"] = card["goal"]
    commands = []
    version = library_versions()["testforge"]
    if not has_libraries(out, plan["modules"], version):
        commands.append(publication(out, plan["modules"], version))
        plan["repair"] = "publish-local"
    commands.append(("test", out, ["test", "--rerun"]))
    return build(out, plan, commands, offline, False)


def build(out, plan, commands, offline, prepare):
    gradle = [str(ROOT / "gradlew"), "--console=plain"] + (["--offline"] if offline else [])
    log = out / "gradle.log"
    if log.is_symlink():
        raise ValueError("Refusing linked log file")
    # Preserve old evidence outside the paths used to judge this invocation.
    archive = None
    for rel in ("build/test-results/test", "build/project", "build/api-discovery/current"):
        source = out / rel
        if source.resolve() != out.resolve() / rel or source.is_symlink():
            raise ValueError("Refusing linked evidence: " + rel)
        if source.exists():
            if archive is None:
                archive = Path(tempfile.mkdtemp(prefix="previous-", dir=out / "build"))
            source.rename(archive / source.name)
    with log.open("w") as stream:
        for stage, directory, args in commands:
            result = subprocess.run(gradle + args, cwd=directory, stdout=stream, stderr=subprocess.STDOUT)
            if result.returncode:
                evidence = out / "build/test-results/test"
                suites = sorted(evidence.glob("TEST-*.xml"))
                try:
                    _, details = junit_evidence(suites)
                except (ET.ParseError, OSError, KeyError, ValueError):
                    # An interrupted build can leave partial XML. Keep the Gradle failure.
                    details = dict(junit=[str(p) for p in suites])
                return dict(plan, status="FAILED", stage=stage, log=str(log),
                            diagnostic=feedback.failure(plan["recipe"], stage, out, suites),
                            **details, **artifacts(out))
    return dict(plan, status="PREPARED") if prepare else verdict(out, plan)
