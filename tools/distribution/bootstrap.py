"""Connect a project to the bundled TestForge runtime. No Git or pip required."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


def provision(archive, prefix):
    raw = archive.read("manifest.json")
    manifest = json.loads(raw)
    runtime = prefix / hashlib.sha256(raw).hexdigest()
    if runtime.is_symlink():
        raise ValueError("Refusing linked runtime")
    fresh = not runtime.exists()
    prefix.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=prefix) as tmp:
        stage = Path(tmp) / "runtime" if fresh else runtime
        for name, expected in manifest["files"].items():
            dest = stage / name
            if dest.resolve() != dest or stage not in dest.parents or ".." in Path(name).parts:
                raise ValueError("Invalid runtime path: " + name)
            if fresh:
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(archive.read("runtime/" + name))
                if name in ("gradlew", "forge"):
                    dest.chmod(0o755)
            if not dest.is_file() or hashlib.sha256(dest.read_bytes()).hexdigest() != expected:
                raise ValueError("Runtime file changed. Choose a clean --prefix: " + name)
        if fresh:
            stage.rename(runtime)
    return runtime, manifest["revision"]


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("project", nargs="?", default=".", type=Path)
    location = parser.add_mutually_exclusive_group()
    location.add_argument("--local", action="store_true", help="keep the runtime inside this project")
    location.add_argument("--prefix", type=Path, help="directory for shared runtime versions")
    parser.add_argument("--agent", action="append", choices=["codex", "claude", "cursor"])
    parser.add_argument("--update", action="store_true", help="switch this project to the bundled version")
    args = parser.parse_args()
    if sys.version_info < (3, 9) or os.name != "posix":
        raise ValueError("Requires Python 3.9+ on Linux or macOS")
    if not args.project.is_dir():
        raise ValueError("Choose an existing application directory")
    data = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share")
    prefix = (args.prefix or data / "testforge/versions").expanduser().resolve()
    if args.local:
        prefix = args.project.resolve() / ".testforge/local/versions"
        ignore = prefix / ".gitignore"
        if prefix.resolve() != prefix or ignore.is_symlink():
            raise ValueError("Refusing linked project runtime")
        prefix.mkdir(mode=0o700, parents=True, exist_ok=True)
        if not ignore.exists():
            with ignore.open("x") as handle:
                handle.write("*\n")
        elif ignore.read_bytes() != b"*\n":
            raise ValueError("Preserved existing runtime .gitignore")
    with zipfile.ZipFile(sys.argv[0]) as archive:
        runtime, revision = provision(archive, prefix)
    cmd = [sys.executable, str(runtime / "tools/recipes/forge.py"), "install", str(args.project.resolve())]
    for agent in args.agent or []:
        cmd.extend(["--agent", agent])
    if args.update:
        cmd.append("--update")
    process = subprocess.run(cmd, stdout=subprocess.PIPE, text=True)
    result = json.loads(process.stdout)
    result.update(runtime=str(runtime), revision=revision)
    if os.environ.get("TESTFORGE_HOME"):
        result["warning"] = "TESTFORGE_HOME overrides the project binding. Unset it to use the bundled version."
    print(json.dumps(result))
    return process.returncode


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as exc:
        print(json.dumps(dict(version=1, status="ERROR", detail=str(exc))))
        sys.exit(1)
