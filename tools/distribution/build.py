"""Build a reproducible Python installer from a committed TestForge revision."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[2]
# Architecture tests also read Dockerfile and the workflow as text.
INCLUDE = [
    "LICENSE", "NOTICE", "README.md", "AGENTS.md", "Dockerfile", ".github/workflows/build.yml",
    "forge", "gradlew", "build.gradle", "settings.gradle", "gradle.properties", "gradle",
    "core", "module-*", "architecture-tests", "example-tests", "smoke-tests/library-consumer",
    "skills/testforge", "tools/recipes", "docs/examples", "tools/distribution/bootstrap.py",
]


def put(archive, name, data):
    archive.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)


def build(output, tag=None):
    if tag and (not re.fullmatch(r"installer-v[0-9]+\.[0-9]+\.[0-9]+", tag)
                or output.name != "TestForge.pyz"):
        raise ValueError("Expected installer-vX.Y.Z and TestForge.pyz")
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    data = subprocess.check_output(["git", "archive", "--format=zip", revision, "--", *INCLUDE], cwd=ROOT)
    files = {}
    with zipfile.ZipFile(io.BytesIO(data)) as source, io.BytesIO() as buf:
        with zipfile.ZipFile(buf, "w") as archive:
            main = "tools/distribution/bootstrap.py"
            put(archive, "__main__.py", source.read(main))
            for name in sorted(source.namelist()):
                if name.endswith("/") or name == main:
                    continue
                content = source.read(name)
                files[name] = hashlib.sha256(content).hexdigest()
                put(archive, "runtime/" + name, content)
            manifest = dict(revision=revision, files=files)
            put(archive, "manifest.json", json.dumps(manifest, sort_keys=True).encode())
        payload = buf.getvalue()
    checksum = hashlib.sha256(payload).hexdigest()
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(payload)
    output.with_name(output.name + ".sha256").write_text(checksum + "  " + output.name + "\n")
    if tag:
        template = subprocess.check_output(
            ["git", "show", revision + ":tools/distribution/install.py.in"], cwd=ROOT, text=True)
        script = template.replace("@TAG@", tag).replace("@CHECKSUM@", checksum)
        output.with_name("install.py").write_text(script, encoding="utf-8")
    print(json.dumps(dict(path=str(output), revision=revision, sha256=checksum, bytes=len(payload))))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, nargs="?", default=ROOT / "build/dist/TestForge.pyz")
    parser.add_argument("--tag", help="generate install.py for an installer-vX.Y.Z GitHub release")
    args = parser.parse_args()
    build(args.output, args.tag)
