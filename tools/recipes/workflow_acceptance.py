"""End-to-end check of managed consumer updates, composition and failure propagation."""
import argparse
import json
import os
import subprocess
from pathlib import Path
import tempfile
import unittest

import engine
import workflow


class Workflow(unittest.TestCase):
    def test_project(self):
        with tempfile.TemporaryDirectory() as directory:
            app = Path(directory) / "sample app"
            app.mkdir()
            env = os.environ.copy()
            env.pop("TESTFORGE_HOME", None)

            def cli(*args):
                return json.loads(subprocess.check_output(args, cwd=app, env=env))

            installed = cli(engine.ROOT / "forge", "install", ".")
            launcher = installed["launcher"]
            hit = cli(launcher, "find", "проверить контракт API", "--starter")["matches"][0]
            self.assertEqual(hit["id"], "contract")
            root = app / "project inputs"
            draft = cli(launcher, "init", hit["id"], "data", "--gate", "--out", root.name)
            payload = root / "payload.json"
            (root / "schema.json").write_text('{"type":"object","required":["id"]}')
            payload.write_text('{"id":1}')
            plan = root / "forge-plan.json"
            out = root / "results"
            first = cli(launcher, *draft["run"], *(["--offline"] if offline else []))
            self.assertEqual(first["status"], "PASSED", first)
            self.assertEqual(first["executed"], 3)
            consumer = out / "contract"
            test = next((consumer / "src").rglob("PayloadTest.java"))
            test.write_text(test.read_text() + "\n// project customization\n")
            self.assertEqual(engine.rerun(consumer, offline)["status"], "PASSED")
            stale = consumer / "build/project/old.txt"
            stale.parent.mkdir(parents=True, exist_ok=True)
            stale.write_text("previous run")
            payload.write_text("{}")
            failure = workflow.pipeline(plan, out, offline=offline, update=True)
            self.assertEqual(failure["stoppedAt"], "contract", failure)
            self.assertEqual(failure["skipped"], ["data", "quality"])
            self.assertTrue(failure["steps"][0]["junit"])
            self.assertFalse(stale.exists())
            self.assertTrue(list(consumer.glob("build/previous-*/project/old.txt")))
            self.assertIn("project customization", test.read_text())


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true")
    offline = parser.parse_args().offline
    unittest.main(argv=["workflow"], verbosity=2)
