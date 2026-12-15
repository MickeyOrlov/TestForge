"""Synchronize generated files without overwriting local edits."""
import hashlib
import json
from pathlib import Path
import tempfile

MARKER = ".testforge.json"


def fingerprint(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read(out):
    marker = out / MARKER
    if out.is_symlink() or marker.is_symlink() or not marker.is_file():
        raise ValueError("Expected a managed consumer with .testforge.json")
    record = json.loads(marker.read_text())
    if not isinstance(record, dict) or record.get("format") != 1 or not isinstance(record.get("files"), dict):
        raise ValueError("Invalid consumer metadata")
    return record


def commit(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as handle:
        handle.write(data)
    Path(handle.name).replace(path)


def sync(out, identity, generate, update):
    previous = read(out) if update else None
    if previous and any(previous.get(k) != v for k, v in identity.items()):
        raise ValueError("Recipe or input mode changed. Choose a separate directory")
    with tempfile.TemporaryDirectory() as tmp:
        stage = Path(tmp)
        generate(stage)
        files = {str(p.relative_to(stage)): fingerprint(p) for p in stage.rglob("*") if p.is_file()}
        if previous and previous["files"].keys() != files.keys():
            raise ValueError("Generated file set changed. Choose a separate directory")
        changed = []
        for rel, digest in files.items():
            dest = out / rel
            if previous:
                if dest.resolve() != out.resolve() / rel or dest.is_symlink():
                    raise ValueError("Refusing a linked output: " + rel)
                if previous["files"][rel] == digest:
                    if not dest.is_file():
                        raise ValueError("Missing generated file: " + rel)
                    continue
                if not dest.is_file() or fingerprint(dest) != previous["files"][rel]:
                    raise ValueError("Preserved local changes to " + rel + ". Resolve before updating")
            changed.append(rel)
        if not previous:
            out.mkdir(parents=True, mode=0o700, exist_ok=False)
        for rel in changed:
            dest = out / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            commit(dest, (stage / rel).read_bytes())
        commit(out / MARKER, json.dumps(dict(identity, format=1, files=files), indent=2).encode())
        return changed
