import tempfile
import unittest
from pathlib import Path

import engine
import forge


class RecipeTest(unittest.TestCase):
    def test_inventory(self):
        modules = {p.name for p in engine.ROOT.glob("module-*") if (p / "build.gradle").is_file()}
        self.assertEqual(modules, {"module-" + key for key in engine.CARDS})
        for name, card in engine.CARDS.items():
            with self.subTest(name=name):
                self.assertTrue((engine.ROOT / card["example"]).is_file())
                if "fixture" in card:
                    self.assertTrue((engine.ROOT / card["fixture"]).is_file())
                self.assertTrue(set(engine.modules(name)) <= modules | {"core"})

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
