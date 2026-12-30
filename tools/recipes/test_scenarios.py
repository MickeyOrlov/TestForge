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

    def test_http_json_starter(self):
        for words in ("проверить ошибки API 4xx JSON", "HTTP JSON", "negative API"):
            result = forge.main(["find", words, "--starter"])
            self.assertEqual(result["suggested"], ["scenario", "http", "json"])
            hit = result["matches"][0]
            self.assertEqual(hit["argv"][:4], ["run", "http", "--config", "http.json"])
            self.assertEqual(hit["templates"]["http.json"]["cases"][1]["status"], 404)

    def test_http_json_validation(self):
        item = dict(id="one", path="/", status=422, json=None)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "http.json"
            def load(cases, allow=False):
                path.write_text(json.dumps(dict(port=8080, allowPut=allow, cases=cases)))
                return engine.inputs_for("http", {"config": str(path)})
            load([item, dict(item, id="two", queryEnv={"q": "TESTFORGE_QUERY_Q"},
                             headerEnv={"X-Token": "TESTFORGE_HEADER_DEMO"})])
            load([dict(item, method="PUT")], True)
            for cases in ([], [item, item], [dict(item, method="PUT")], [dict(item, method="DELETE")],
                          [dict(item, path="//remote")], [dict(item, path="/../x")], [dict(item, status=True)],
                          [dict(item, headerEnv={"Host": "TESTFORGE_HEADER_HOST"})],
                          [dict(item, queryEnv={"token": "literal"})], [dict(item, id="bad id")],
                          [dict(item, extra=0)], [dict(id="one", path="/", status=200)]):
                with self.subTest(cases=cases), self.assertRaises(ValueError):
                    load(cases)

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
            report.write_text('<testsuite><testcase name="case-missing"><failure type="org.example.Bad" message="private-value-742"/>'
                              '</testcase></testsuite>')
            for name in engine.CARDS:
                detail = feedback.failure(name, "test", tmp, [report])
                self.assertEqual(detail["exceptions"], ["Bad"])
                self.assertTrue(detail["action"])
                if name == "http":
                    self.assertEqual(detail["failed"], ["missing"])
                self.assertNotIn("private-value-742", json.dumps(detail))
                self.assertEqual(feedback.failure(name, "test", tmp, [])["code"], "BUILD_FAILED")
            (Path(tmp) / "gradle.log").write_text("Received status code 429 from server: private-value-742")
            limited = feedback.failure("http", "publish-local", tmp, [])
            self.assertEqual(limited["code"], "DEPENDENCY_DOWNLOAD_LIMITED")
            self.assertNotIn("private-value-742", json.dumps(limited))


if __name__ == "__main__":
    unittest.main()
