"""Local prerequisites. Tool probes never read credential values into the result."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile


def probe(cmd):
    try:
        result = subprocess.run(cmd, capture_output=True, timeout=6, text=True)
        return (result.stdout + result.stderr).strip() if result.returncode == 0 else ""
    except (OSError, subprocess.TimeoutExpired, UnicodeError):
        return ""


def chromium(root, gradle):
    catalog = (root / "gradle/libs.versions.toml").read_text()
    version = re.search(r'^playwright = "([^"]+)"', catalog, re.M)[1]
    jars = gradle / "caches/modules-2/files-2.1/com.microsoft.playwright/driver-bundle" / version
    revision = None
    for jar in jars.glob("*/*.jar"):
        try:
            with zipfile.ZipFile(jar) as bundle:
                for name in bundle.namelist():
                    if name.endswith("/package/browsers.json"):
                        entries = json.loads(bundle.read(name))["browsers"]
                        revision = next(e["revision"] for e in entries if e["name"] == "chromium-headless-shell")
                        break
        except (OSError, zipfile.BadZipFile, ValueError, KeyError, StopIteration):
            continue
    default = Path.home() / "Library/Caches" if sys.platform == "darwin" else Path(os.getenv("XDG_CACHE_HOME", Path.home()/".cache"))
    cache = Path(os.getenv("PLAYWRIGHT_BROWSERS_PATH", default / "ms-playwright"))
    installed = bool(revision and any(p.is_file() and os.access(p, os.X_OK)
                     for p in (cache / ("chromium_headless_shell-" + str(revision))).glob("*/*")
                     if p.name in ("headless_shell", "chrome-headless-shell")))
    return dict(playwright=version, revision=revision, installed=installed)


def check(root, recipe=None, live=False):
    gradle = Path(os.environ.get("GRADLE_USER_HOME", Path.home()/".gradle"))
    home = os.environ.get("JAVA_HOME")
    java = str(Path(home) / "bin/java") if home else "java"
    version = re.search(r'version "(\d+)', probe([java, "-version"]))
    major = int(version[1]) if version else 0
    javac = str(Path(home)/"bin/javac") if home else "javac"
    has_jdk = bool(re.search(r"javac 21\b", probe([javac, "-version"])))
    if not has_jdk and sys.platform == "darwin":
        has_jdk = "21." in probe(["/usr/libexec/java_home", "-V"])
    if not has_jdk:
        has_jdk = any(p.is_file() for folder in (gradle / "jdks", Path("/usr/lib/jvm"))
                      for p in folder.glob("*21*/bin/javac"))
    wrapper = root / "gradlew"
    missing = []
    if not os.access(wrapper, os.X_OK) or not (root/"gradle/wrapper/gradle-wrapper.jar").is_file():
        missing.append("Gradle wrapper")
    if major < 17:
        missing.append("Java launcher >=17")
    if not has_jdk:
        missing.append("JDK 21 (or allow Gradle provisioning)")
    browser = chromium(root, gradle)
    if recipe in ("web-playwright", "a11y") and not browser["installed"]:
        missing.append("./gradlew :module-web-playwright:playwrightInstall")
    env = {"auth": ["TESTFORGE_ROLE_TOKEN"]}
    if live:
        env.update(db=["TESTFORGE_DB_USER", "TESTFORGE_DB_PASSWORD"],
                   rabbitmq=["TESTFORGE_RABBIT_USER", "TESTFORGE_RABBIT_PASSWORD"])
    missing.extend(k for k in env.get(recipe, []) if not os.getenv(k))
    docker = shutil.which("docker")
    docker_status = "absent"
    if docker:
        docker_status = "installed"
        if not os.getenv("DOCKER_HOST") and not os.getenv("DOCKER_CONTEXT"):
            endpoint = probe([docker, "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"])
            if endpoint.startswith("unix://"):
                docker_status = "running" if probe([docker, "version", "--format", "{{.Server.Version}}"]) else "unavailable"
    return dict(status="BLOCKED" if missing else "READY", java=major, toolchain=21, jdk21=has_jdk,
                wrapper=str(wrapper), chromium=browser, docker=docker_status, missing=missing,
                python=sys.version.split()[0], optional={name: bool(shutil.which(name)) for name in ("k6","appium","node")},
                scope="local prerequisites; services and dependency resolution not tested")
