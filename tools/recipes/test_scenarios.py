"""Catalog coverage, reusable plans and safe failure messages."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import engine
import feedback
import forge
import scenario_acceptance
import scenarios


class Scenarios(unittest.TestCase):
    def test_inventory(self):
        names = set(engine.CARDS)
        self.assertEqual(names, set(scenarios.SCENARIOS))
        self.assertEqual(names, set(feedback.HINTS))
        for name in names:
            variants = forge.main(["scenario", name])["scenarios"]
            self.assertGreaterEqual(len(variants), 2)
            self.assertEqual(any(v["live"] for v in variants.values()), "live" in engine.CARDS[name])
            for variant in variants:
                with self.subTest(recipe=name, variant=variant), tempfile.TemporaryDirectory() as tmp:
                    scenario_acceptance.check(Path(tmp), name, variant, 8080)

    def test_overrides(self):
        args = ["scenario", "http", "probes", "--set", "port=8123", "--gate"]
        plan = forge.main(args)["templates"]["forge-plan.json"]
        first, second, gate = plan["steps"]
        self.assertEqual(first["inputs"], dict(port=8123, path="/ready"))
        self.assertEqual(second["inputs"], dict(port=8123, path="/live"))
        self.assertEqual(gate["from"], [first["id"], second["id"]])
        self.assertEqual(forge.main(["scenario", "http", "probes"])["templates"]["forge-plan.json"]
                         ["steps"][0]["inputs"]["port"], 8080)
        data = forge.main(["scenario", "data", "account", "--set", 'variables={"tenant":"one","user":"two"}'])
        self.assertEqual(data["templates"]["data.json"]["variables"]["tenant"], "one")
        contract = forge.main(["scenario", "contract", "payload", "--set", "schema=file with spaces.json"])
        self.assertIn(str(Path("file with spaces.json").resolve()), contract["supply"])

    def test_invalid_args(self):
        for args in [["http", "missing"], ["http", "health", "--run"], ["data", "order", "--offline"],
                     ["quality", "suite", "--gate"], ["api-explorer", "get", "--set", "basePath=//evil"],
                     ["http", "probes", "--set", "port=true"], ["db", "postgres", "--set", "password=x"],
                     ["api-explorer", "get", "--set", "maxRequests=201"]]:
            with self.assertRaises(ValueError):
                forge.main(["scenario", *args])

    def test_run_is_explicit(self):
        with tempfile.TemporaryDirectory() as tmp, patch("workflow.pipeline") as execute:
            execute.return_value = {"status": "PASSED"}
            root = Path(tmp)
            args = ["scenario", "http", "health", "--out"]
            forge.main(args + [str(root / "draft")])
            execute.assert_not_called()
            self.assertEqual(forge.main(args + [str(root / "go"), "--run", "--offline"])["status"], "PASSED")
            execute.assert_called_once_with(root / "go/forge-plan.json", root / "go/results", offline=True)

    def test_diagnostics(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = Path(tmp) / "TEST-example.xml"
            report.write_text('<testsuite><testcase><failure type="org.example.Bad" message="private-value-742"/>'
                              '</testcase></testsuite>')
            for name in engine.CARDS:
                detail = feedback.failure(name, "test", tmp, [report])
                self.assertEqual(detail["exceptions"], ["Bad"])
                self.assertTrue(detail["action"])
                self.assertNotIn("private-value-742", json.dumps(detail))
                self.assertEqual(feedback.failure(name, "test", tmp, [])["code"], "BUILD_FAILED")


if __name__ == "__main__":
    unittest.main()
