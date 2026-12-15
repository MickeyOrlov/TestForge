"""Install a real release in temporary applications without a Git executable."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from build import build


class Installer(unittest.TestCase):
    def test_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            package = root / "TestForge.pyz"
            build(package, "installer-v1.2.0")
            checksum = hashlib.sha256(package.read_bytes()).hexdigest()
            build(package)
            self.assertEqual(hashlib.sha256(package.read_bytes()).hexdigest(), checksum)
            self.assertEqual((root / "TestForge.pyz.sha256").read_text().split()[0], checksum)
            env = dict(os.environ, XDG_DATA_HOME=str(root / "user files"), PATH=str(root / "empty"))
            env.pop("TESTFORGE_HOME", None)
            app = root / "my app"
            app.mkdir()

            def run(*args, expected=0):
                result = subprocess.run([sys.executable, *args], cwd=app, env=env,
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
                return json.loads(result.stdout)

            # Exercise the release entry point with a local curl stand-in.
            download = root / "empty/curl"
            download.parent.mkdir()
            download.write_text('#!/bin/sh\nwhile [ "$1" != "--output" ]; do shift; done\n/bin/cp "$ARCHIVE" "$2"\n')
            download.chmod(0o755)
            script = root / "install.py"
            env["ARCHIVE"] = str(script)
            bad = subprocess.run([sys.executable, "-I", script], cwd=app, env=env, capture_output=True)
            self.assertNotEqual(bad.returncode, 0)
            self.assertIn(b"checksum mismatch", bad.stderr)
            self.assertFalse((app / ".testforge").exists())
            env["ARCHIVE"] = str(package)
            first = run("-I", script)
            self.assertEqual(first["status"], "INSTALLED")
            runtime = Path(first["runtime"])
            self.assertFalse((runtime / ".git").exists())
            self.assertFalse((runtime / "tools/distribution").exists())
            self.assertTrue(os.access(runtime / "gradlew", os.X_OK))
            self.assertEqual(run(package)["changed"], [])
            other = root / "another app"
            other.mkdir()
            self.assertEqual(run(package, other, "--agent", "claude")["runtime"], str(runtime))
            self.assertFalse((other / ".agents").exists())
            self.assertTrue((other / ".claude/skills/testforge/SKILL.md").exists())
            launcher = first["launcher"]
            self.assertEqual(len(run(launcher, "list")["recipes"]), 28)
            self.assertEqual(run(launcher, "find", "проверить авторизацию API")["matches"][0]["id"], "auth")
            local = root / "portable app"
            local.mkdir()
            linked = run(package, local, "--local")
            self.assertTrue(Path(linked["runtime"]).is_relative_to(local))
            self.assertEqual(run(package, local, "--local")["changed"], [])
            moved = local.rename(root / "moved")
            self.assertEqual(run(moved / ".testforge/forge", "find", "auth")["matches"][0]["id"], "auth")
            trap = root / "linked"
            trap.mkdir()
            (trap / ".testforge").symlink_to(other / ".testforge", target_is_directory=True)
            self.assertIn("linked", run(package, trap, "--local", expected=1)["detail"])
            (runtime / "forge").write_text("modified")
            self.assertIn("Runtime file changed", run(package, expected=1)["detail"])
            self.assertEqual((runtime / "forge").read_text(), "modified")
            new = ["--prefix", root / "another location"]
            self.assertIn("--update", run(package, *new, expected=1)["detail"])
            second = run(package, *new, "--update")
            self.assertNotEqual(second["runtime"], str(runtime))
            self.assertEqual(second["changed"], [".testforge/local/checkout.json"])


if __name__ == "__main__":
    unittest.main()
