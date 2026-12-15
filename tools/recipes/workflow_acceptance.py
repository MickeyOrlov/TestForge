"""End-to-end check of managed consumer updates, composition and failure propagation."""
import argparse
import json
from pathlib import Path
import tempfile
import unittest

import engine
import workflow


class Workflow(unittest.TestCase):
    def test_project(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            schema = root / "schema.json"
            payload = root / "payload.json"
            schema.write_text('{"type":"object","required":["id"]}')
            payload.write_text('{"id":1}')
            plan = root / "plan.json"
            plan.write_text(json.dumps({"steps": [
                {"id": "message", "recipe": "contract", "inputs": {"schema":schema.name,"payload":payload.name}},
                {"recipe": "quality", "from": ["message"]},
            ]}))
            out = root / "results"
            first = workflow.pipeline(plan, out, offline=offline)
            self.assertEqual(first["status"], "PASSED", first)
            self.assertEqual(first["executed"], 2)
            consumer = out / "message"
            test = next((consumer / "src").rglob("PayloadTest.java"))
            test.write_text(test.read_text() + "\n// project customization\n")
            self.assertEqual(engine.rerun(consumer, offline)["status"], "PASSED")
            stale = consumer / "build/project/old.txt"
            stale.parent.mkdir(parents=True, exist_ok=True)
            stale.write_text("previous run")
            payload.write_text("{}")
            failure = workflow.pipeline(plan, out, offline=offline, update=True)
            self.assertEqual(failure["stoppedAt"], "message", failure)
            self.assertEqual(failure["skipped"], ["quality"])
            self.assertTrue(failure["steps"][0]["junit"])
            self.assertFalse(stale.exists())
            self.assertTrue(list(consumer.glob("build/previous-*/project/old.txt")))
            self.assertIn("project customization", test.read_text())


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true")
    offline = parser.parse_args().offline
    unittest.main(argv=["workflow"], verbosity=2)
