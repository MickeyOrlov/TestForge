"""Connect a project to a shared checkout without modifying agent configuration."""
import hashlib
import json
import os
from pathlib import Path

import engine
import managed

AGENTS = {"codex": ".agents", "cursor": ".agents", "claude": ".claude"}
LAUNCHER = ".testforge/forge"
RECORD = ".testforge/install.json"
LOCAL = ".testforge/local/checkout.json"
IGNORE = ".testforge/local/.gitignore"


def target(root, name):
    path = root
    for part in Path(name).parts:
        path = path / part
        if path.is_symlink():
            raise ValueError("Refusing linked install path: " + name)
        if path.exists() and path != root / name and not path.is_dir():
            raise ValueError("Expected directory: " + str(path))
    if path.exists() and not path.is_file():
        raise ValueError("Expected file: " + name)
    return path


def digest(data):
    return hashlib.sha256(data).hexdigest()


def install(directory, agents=None, dry_run=False, update=False):
    root = Path(directory).resolve(strict=True)
    if not root.is_dir() or root == engine.ROOT:
        raise ValueError("Choose an existing application directory outside the TestForge root")
    selected = sorted(set(agents or AGENTS))
    skill = (engine.ROOT / "skills/testforge/SKILL.md").read_bytes()
    files = {LAUNCHER: (engine.HERE / "templates/launcher.py.in").read_bytes()}
    for agent in selected:
        files[AGENTS[agent] + "/skills/testforge/SKILL.md"] = skill

    record = target(root, RECORD)
    original = record.read_bytes() if record.exists() else None
    previous = json.loads(original) if original is not None else {"format": 1, "files": {}}
    if (not isinstance(previous, dict) or previous.get("format") != 1
            or not isinstance(previous.get("files"), dict)):
        raise ValueError("Unrecognized TestForge install record")
    hashes = previous["files"].copy()
    for name, data in files.items():
        hashes[name] = digest(data)
    files[RECORD] = (json.dumps(dict(format=1, files=hashes), sort_keys=True, indent=2) + "\n").encode()
    files[IGNORE] = b"/checkout.json\n"
    files[LOCAL] = (json.dumps({"testforgeHome": str(engine.ROOT)}) + "\n").encode()

    # Preflight every destination before creating even the first directory.
    changes = []
    for name, data in files.items():
        path = target(root, name)
        if path.exists():
            current = path.read_bytes()
            if current == data:
                if name == LAUNCHER and not os.access(path, os.X_OK):
                    changes.append(name)
                continue
            if name == RECORD:
                if current != original or set(previous) != {"format", "files"}:
                    raise ValueError("Unexpected install record changes")
            elif name == LOCAL:
                binding = json.loads(current)
                if not isinstance(binding, dict) or set(binding) != {"testforgeHome"}:
                    raise ValueError("Preserved existing file: " + name)
                if not update or original is None:
                    raise ValueError("Different checkout. Use --update to relink")
            elif previous["files"].get(name) != digest(current):
                raise ValueError("Preserved existing file: " + name)
            elif not update:
                raise ValueError("Use --update to refresh " + name)
        changes.append(name)

    if not dry_run:
        for name in changes:
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            managed.commit(path, files[name])
            if name == LAUNCHER:
                path.chmod(0o755)
    return dict(status="PLAN" if dry_run else "INSTALLED", project=str(root),
                agents=selected, changed=changes, launcher="./" + LAUNCHER)
