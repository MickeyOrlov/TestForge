import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import engine
import forge


class RecipeTest(unittest.TestCase):
    def test_gradle_failure_keeps_executed_count_and_ignores_stale_xml(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            xml = out / "build/test-results/test/TEST-test.xml"

            def fail(*args, **kwargs):
                xml.parent.mkdir(parents=True)
                xml.write_text('<testsuite tests="3" failures="1" errors="0" skipped="1"/>')
                return engine.subprocess.CompletedProcess([], 1)

            with patch.object(engine.subprocess, "run", side_effect=fail):
                result = engine.build(out, dict(recipe="web"), [("test", out, ["test"])], True, False)
            self.assertEqual(result["executed"], 2)
            self.assertEqual(result["status"], "FAILED")
            self.assertEqual(result["diagnostic"]["code"], "CHECK_FAILED")
            with patch.object(engine.subprocess, "run", return_value=engine.subprocess.CompletedProcess([], 1)):
                result = engine.build(out, dict(recipe="web"), [("test", out, ["test"])], True, False)
            self.assertEqual(result["executed"], 0)
            self.assertEqual(result["junit"], [])

    def test_yaml_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            spec = root / "api.yaml"
            spec.write_text("openapi: 3.1.0\npaths: {}\nexample: &a {200: true, on: '09', date: 2020-01-02}\ncopy: *a")
            direct = engine.inputs_for("api-discovery", {"spec": spec})
            self.assertEqual(json.loads(direct["spec"])["copy"], {"200": True, "on": "09", "date": "2020-01-02"})
            config = root / "config.json"
            config.write_text(json.dumps({"spec": spec.name}))
            self.assertEqual(engine.inputs_for("api-codegen", {"config": config})["spec"], direct["spec"])
            for fragment in ["openapi: 3.1.0", "schema: {$ref: 'file:other.yml'}", "x: !!python/object:foo {}",
                             "x: &loop [*loop]", "x: [", "---\nopenapi: 3.0.1"]:
                spec.write_text("openapi: 3.0.3\n" + fragment)
                with self.assertRaises(ValueError):
                    engine.inputs_for("api-discovery", {"spec": spec})

    def test_header_environment_is_optional_and_explicit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/"openapi.json").write_text('{"openapi":"3.0.3"}')
            config = root/"live.json"
            sample = dict(engine.CARDS["api-explorer"]["live"]["sample"])
            sample.pop("headerEnv")
            config.write_text(json.dumps(sample))
            data = engine.inputs_for("api-explorer", {"live_config":config})
            self.assertEqual(json.loads(data["config.json"])["headerEnv"], {})
            older = {k: v for k, v in sample.items() if k not in ("otherHeaderEnv", "sendUndeclaredHeaders")}
            config.write_text(json.dumps(older))
            loaded = json.loads(engine.inputs_for("api-explorer", {"live_config":config})["config.json"])
            self.assertEqual((loaded["otherHeaderEnv"], loaded["sendUndeclaredHeaders"]), ({}, False))
            for hdr in [{"X-ID":"literal"}, {"Host":"TESTFORGE_HEADER_ID"}, {"X-ID":"HOME"},
                        {"X-ID":"TESTFORGE_HEADER_ID","x-id":"TESTFORGE_HEADER_ALT"}]:
                config.write_text(json.dumps(dict(sample, headerEnv=hdr)))
                with self.assertRaises(ValueError):
                    engine.inputs_for("api-explorer", {"live_config":config})

    def test_cold_browser_cache_and_jdk(self):
        import diagnostics
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            home = root/"JDK 21"
            (home/"bin").mkdir(parents=True)
            (home/"release").write_text('JAVA_VERSION="21.0.3"')
            shell = root/"chromium_headless_shell-1217/linux/chrome-headless-shell"
            shell.parent.mkdir(parents=True)
            for binary in [home/"bin/java", home/"bin/javac", shell]:
                binary.touch()
                binary.chmod(0o755)
            with patch.dict("os.environ", PLAYWRIGHT_BROWSERS_PATH=tmp, JAVA_HOME=str(home),
                            GRADLE_USER_HOME=tmp), patch("diagnostics.probe", return_value='version "17"'):
                result = diagnostics.check(engine.ROOT, "web-playwright")
                self.assertTrue(result["chromium"]["installed"])
                self.assertFalse(result["jdk21Active"])
                self.assertEqual(result["jdk21Home"], str(home))
                self.assertIn("export JAVA_HOME=", result["advice"][0])
                shell.unlink()
                self.assertEqual(diagnostics.check(engine.ROOT, "a11y")["status"], "BLOCKED")

    def test_inventory(self):
        modules = {p.name for p in engine.ROOT.glob("module-*") if (p / "build.gradle").is_file()}
        # No standalone QA recipe: the console displays existing reports, testgen writes draft
        # tests a person reviews before they run, and `testforge run` judges tests in another language.
        no_recipe = {"module-console", "module-testgen", "module-run"}
        self.assertEqual(modules, no_recipe | {"module-" + key for key in engine.CARDS})
        for name, card in engine.CARDS.items():
            with self.subTest(name=name):
                self.assertTrue((engine.ROOT / card["example"]).is_file())
                if "fixture" in card:
                    self.assertTrue((engine.ROOT / card["fixture"]).is_file())
                self.assertTrue(set(engine.modules(name)) <= modules | {"core"})

    def test_every_card_has_a_project_entry(self):
        for name, card in engine.CARDS.items():
            with self.subTest(name=name):
                self.assertTrue(card["inputs"])
                if "config" in card["inputs"]:
                    self.assertEqual(set(card["fields"]), set(card["sample"]))
                    self.assertTrue(card["usage"])
                    self.assertTrue((engine.HERE / "templates/project" / (name + ".java.in")).is_file())
                if "live" in card:
                    self.assertEqual(set(card["live"]["fields"]), set(card["live"]["sample"]))
                    self.assertTrue((engine.HERE / "templates/project" / (name + ".live.java.in")).is_file())

    def test_config_resolution_and_isolation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = root / "config.json"
            (root / "spec.json").write_text('{"openapi":"3.0.3","paths":{}}')
            config.write_text('{"spec":"spec.json"}')
            data = engine.inputs_for("api-codegen", {"config":config})
            self.assertEqual(data["spec"], (root / "spec.json").read_text())
            config.write_text(json.dumps(engine.CARDS["kafka"]["live"]["sample"]))
            with self.assertRaises(ValueError):
                engine.inputs_for("kafka", {"config":config})
            plan = forge.main(["plan", "kafka", "--live-config", str(config)])
            self.assertIn("Kafka", plan["check"])
            self.assertNotIn("contains", plan)
            for args in [["--config", str(config), "--live-config", str(config)],
                         ["--demo", "--config", str(config)]]:
                with self.assertRaises(ValueError):
                    forge.main(["plan", "kafka"] + args)

    def test_reject_invalid_configs(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.json"
            (Path(tmp) / "response.json").write_text("{}")
            for name, changes in [("auth", {"port":True}), ("security", {"status":999}),
                                  ("web", {"path":"//other"}), ("state", {"tags":[]}),
                                  ("data", {"variables":{}}), ("db", {"unknown":1})]:
                config.write_text(json.dumps(dict(engine.CARDS[name]["sample"], **changes)))
                with self.subTest(name=name), self.assertRaises(ValueError):
                    engine.inputs_for(name, {"config":config})

    def test_nested_dependencies(self):
        self.assertEqual(set(engine.modules("db-contract")), {"core", "module-db-contract", "module-db", "module-data"})
        self.assertEqual(set(engine.modules("http")), {"module-http", "core"})

    def test_missing_and_mixed_inputs(self):
        for args in [["http"], ["http", "--port", "80", "--demo"], ["contract", "--schema", "file"],
                     ["http", "--path", "/"], ["web", "--port", "1234"], ["http", "--port", "0"],
                     ["http", "--port", "8080", "--path", "//example.com"]]:
            with self.subTest(args=args), self.assertRaises(ValueError):
                forge.main(["plan"] + args)

    def test_plan_and_output_collision(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "new"
            plan = forge.main(["plan", "http", "--port", "8080", "--out", str(out)])
            self.assertEqual(plan["mode"], "project")
            self.assertFalse(out.exists())
            out.mkdir()
            with self.assertRaises(ValueError):
                forge.main(["run", "http", "--demo", "--out", str(out)])

    def test_external_refs(self):
        engine.bundled({"items": [{"$ref": "#/components/schemas/A"}]})
        with self.assertRaises(ValueError):
            engine.bundled({"items": [{"$ref": "other.json"}]})

    def test_never_pass_without_execution(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            plan = dict(recipe="http", mode="demo")
            self.assertEqual(engine.verdict(out, plan)["status"], "NOT_MEASURED")
            xml = out / "build/test-results/test/TEST-test.xml"
            xml.parent.mkdir(parents=True)
            for skipped, errors, expected in [(1, 0, "NOT_MEASURED"), (0, 1, "FAILED"), (0, 0, "DEMO_PASSED")]:
                xml.write_text(f'<testsuite tests="1" failures="0" errors="{errors}" skipped="{skipped}"/>')
                self.assertEqual(engine.verdict(out, plan)["status"], expected)


if __name__ == "__main__":
    unittest.main()
