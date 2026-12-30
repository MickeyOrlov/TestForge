import json
import os
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import forge
import managed
import workflow
import search


class TaskSearch(unittest.TestCase):
    def test_tasks(self):
        queries = json.loads(Path(__file__).with_name("task_queries.json").read_text(encoding="utf-8"))
        self.assertEqual(set(queries), set(forge.engine.CARDS))
        self.assertEqual(set(queries), set(search.TASKS))
        with patch("discovery.inspect_project", side_effect=AssertionError):
            for name, query in queries.items():
                with self.subTest(recipe=name):
                    for text in (query, name, "module-" + name):
                        hit = forge.main(["find", text, "--limit", "1"])["matches"][0]
                        self.assertEqual(hit["id"], name)
                        self.assertEqual(forge.main(hit["next"].split())["recipe"], name)

    def test_openapi_intent(self):
        for query in ("проверить контракт OpenAPI на живом API", "validate Swagger contract",
                      "check all GET endpoints in OpenAPI"):
            hit = forge.main(["find", query, "--starter"])["matches"][0]
            self.assertEqual(hit["id"], "api-explorer")
        live = forge.main(["find", "проверить контракт OpenAPI на живом API", "--starter"])
        self.assertEqual(live["suggested"], ["scenario", "api-explorer", "get"])
        self.assertIn("alternatives", forge.main(["find", "openapi", "--starter"]))

    def test_live_starter_matches_scenario(self):
        for query in ("FastAPI GET endpoints", "проверить живой API", "check all GET endpoints in OpenAPI"):
            result = forge.main(["find", query, "--starter"])
            hit = result["matches"][0]
            self.assertEqual(hit["id"], "api-explorer")
            self.assertIn("get", hit["variants"])
            self.assertIn("--live-config", hit["argv"])
            self.assertEqual(hit["supply"], ["openapi.json"])
            preview = forge.main(result["suggested"])
            self.assertEqual(preview["status"], "PLAN")
            for filename, template in hit["templates"].items():
                self.assertEqual(template, preview["templates"][filename])
        captured = forge.main(["find", "captured GET response OpenAPI", "--starter"])
        self.assertIn("--config", captured["matches"][0]["argv"])
        self.assertEqual(captured["suggested"][-1], "response")
        for text, variant in [("health endpoint", "health"), ("readiness liveness", "probes"),
                              ("visible heading on page", "heading")]:
            result = forge.main(["find", text, "--starter"])
            self.assertEqual(result["suggested"][-1], variant)
            self.assertEqual(forge.main(result["suggested"])["status"], "PLAN")

    def test_access_intent(self):
        for query in ("check that one user cannot read another user's data", "IDOR", "проверить изоляцию аккаунтов",
                      "пользователь не видит чужие данные"):
            result = forge.main(["find", query, "--starter"])
            self.assertEqual(result["suggested"], ["scenario", "api-explorer", "access"])
            self.assertEqual(result["matches"][0]["templates"]["api-explorer.live.json"],
                             forge.main(result["suggested"])["templates"]["api-explorer.live.json"])
        for query in ("find bugs in a REST API", "найти баги в API"):
            self.assertEqual(forge.main(["find", query])["suggested"], ["scenario", "api-explorer", "get"])
        self.assertEqual(forge.main(["find", "role permissions"])["matches"][0]["id"], "auth")

    def test_boundaries(self):
        self.assertEqual(forge.main(["find", "check", "API", "authorization"])["matches"][0]["id"], "auth")
        self.assertEqual(forge.main(["find", "check Kafka message payload"])["matches"][0]["id"], "kafka")
        self.assertEqual(forge.main(["find", "unknown", "task"])["matches"], [])
        self.assertEqual(len(forge.main(["find", "openapi", "--limit", "2"])["matches"]), 2)
        for args in [[], ["!!!"], ["db", "--limit", "0"], ["db", "--limit", "11"]]:
            with self.assertRaises(ValueError):
                forge.main(["find", *args])


class Workflows(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_install(self):
        args = ["install", str(self.root)]
        preview = forge.main(args + ["--dry-run"])
        self.assertEqual(list(self.root.iterdir()), [])
        for filename in ("AGENTS.md", "CLAUDE.md", "forge"):
            (self.root / filename).write_text("private")
        result = forge.main(args)
        self.assertEqual(result["changed"], preview["changed"])
        self.assertEqual(forge.main(args)["changed"], [])
        for filename in ("AGENTS.md", "CLAUDE.md", "forge"):
            self.assertEqual((self.root / filename).read_text(), "private")
        for filename in result["changed"]:
            if filename.endswith("checkout.json"):
                continue
            self.assertNotIn(str(forge.engine.ROOT), (self.root / filename).read_text())
        for base in (".claude", ".agents"):
            skill = self.root / base / "skills/testforge/SKILL.md"
            self.assertIn("./.testforge/forge find", skill.read_text())
        launcher = self.root / result["launcher"]
        self.assertTrue(os.access(launcher, os.X_OK))
        local = self.root / ".testforge/local/checkout.json"
        local.rename(local.with_suffix(".backup"))
        env = dict(os.environ, TESTFORGE_HOME="")
        run = subprocess.run([launcher, "list"], env=env, capture_output=True)
        self.assertEqual(json.loads(run.stdout)["status"], "ERROR")
        env["TESTFORGE_HOME"] = str(forge.engine.ROOT)
        data = subprocess.check_output([launcher, "list"], env=env)
        self.assertEqual(len(json.loads(data)["recipes"]), len(forge.engine.CARDS))

    def test_install_preserves_edits_and_rejects_links(self):
        args = ["install", str(self.root)]
        (self.root / ".claude").symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(ValueError):
            forge.main(args)
        self.assertFalse((self.root / ".testforge").exists())
        forge.main(args + ["--agent", "cursor"])
        skill = self.root / ".agents/skills/testforge/SKILL.md"
        skill.write_text("custom")
        with self.assertRaises(ValueError):
            forge.main(args + ["--agent", "codex", "--update"])
        self.assertEqual(skill.read_text(), "custom")

    def test_install_relink(self):
        args = ["install", str(self.root), "--agent", "claude"]
        forge.main(args)
        self.assertFalse((self.root / ".agents").exists())
        local = self.root / ".testforge/local/checkout.json"
        local.write_text('{"testforgeHome":"/missing"}')
        with self.assertRaises(ValueError):
            forge.main(args)
        self.assertEqual(forge.main(args + ["--update"])["changed"], [".testforge/local/checkout.json"])
        self.assertEqual(json.loads(local.read_text())["testforgeHome"], str(forge.engine.ROOT))

    def test_starters(self):
        for name in forge.engine.CARDS:
            with self.subTest(recipe=name):
                root = self.root / name
                hit = forge.main(["find", name, "--starter"])["matches"][0]
                draft = forge.main(["init", name, "--out", str(root)])
                self.assertEqual(draft["status"], "DRAFT")
                for filename, sample in hit.get("templates", {}).items():
                    self.assertEqual(json.loads((root / filename).read_text()), sample)
                self.assertEqual(sorted(hit.get("supply", [])), draft["supply"])
                for filename in draft["supply"]:
                    (root / filename).write_text('{"openapi":"3.0.3"}')
                self.assertEqual(forge.main(draft["validate"])["status"], "PLAN")
                argv = hit["argv"]
                # Resolve file arguments the same way a caller in the draft directory would.
                args = [str(root / val) if val in draft["edit"] + draft["supply"] else val
                        for val in argv[1:argv.index("--out")]]
                self.assertEqual(forge.main(["plan", *args])["status"], "PLAN")
        self.assertEqual(forge.main(["find", "unknown", "--starter"])["matches"], [])
        self.assertEqual(len(forge.main(["find", "OpenAPI", "--starter"])["matches"]), 1)

    def test_pipeline_draft(self):
        root = self.root / "project inputs"
        args = ["init", "http", "db", "kafka", "rabbitmq", "--gate", "--out", str(root)]
        draft = forge.main(args)
        self.assertEqual(draft["supply"], ["kafka-records.json", "orders.csv", "rabbitmq-records.json"])
        with self.assertRaises(FileNotFoundError):
            forge.main(draft["validate"])
        (root / "db.json").write_text("edited")
        with self.assertRaises(FileExistsError):
            forge.main(args)
        self.assertEqual((root / "db.json").read_text(), "edited")
        for invalid in [["db", "db"], ["quality", "--gate"], ["http", "--live", "db"]]:
            with self.assertRaises(ValueError):
                forge.main(["init", *invalid, "--out", str(self.root / "invalid")])
        self.assertFalse((self.root / "invalid").exists())

    def test_live_drafts(self):
        for name, card in forge.engine.CARDS.items():
            if "live" in card:
                root = self.root / name
                draft = forge.main(["init", name, "--live", name, "--out", str(root)])
                for filename in draft["supply"]:
                    (root / filename).write_text('{"openapi":"3.0.3"}')
                self.assertTrue(forge.main(draft["validate"])["steps"][0]["live"])

    def test_inspect(self):
        (self.root/"package.json").write_text('{"scripts":{"test":"kafka"},"dependencies":{"next":"*"}}')
        (self.root/"requirements.txt").write_text("fastapi[standard]\npsycopg\npika\n# kafka")
        (self.root/"pom.xml").write_text("<artifactId>spring-boot-parent</artifactId>")
        (self.root/".env").write_text("TOKEN=do-not-read")
        (self.root/"node_modules").mkdir()
        (self.root/"node_modules/package.json").write_text('{"dependencies":{"kafkajs":"*"}}')
        (self.root/"openapi.json").write_text('{"openapi":"3.0.3"}')
        data = forge.main(["inspect", str(self.root), "--write"])
        self.assertEqual(data["stack"], ["FastAPI","Next.js","OpenAPI","PostgreSQL","RabbitMQ","Spring Boot"])
        self.assertNotIn("do-not-read", json.dumps(data))
        self.assertEqual(data["ready"], 1)
        self.assertEqual(forge.main(["pipeline",data["file"],"--plan"])["status"], "PLAN")
        with self.assertRaises(FileExistsError):
            forge.main(["inspect", str(self.root), "--write"])

    def test_inspect_yaml(self):
        (self.root/"openapi.yml").write_text("openapi: 3.0.3\npaths: {}")
        data = forge.main(["inspect", str(self.root), "--write"])
        self.assertEqual(data["ready"], 1)
        self.assertEqual(forge.main(["pipeline", data["file"], "--plan"])["status"], "PLAN")

    def test_inspect_config(self):
        cfg = self.root/".testforge"
        cfg.mkdir()
        (cfg/"data.json").write_text('{"template":"%{id}%","variables":{"id":"do-not-show"}}')
        (cfg/"quality.json").write_text('{}')
        result = forge.main(["inspect", str(self.root)])
        self.assertEqual(result["ready"], 1)
        self.assertIn("quality",result["missing"])
        self.assertNotIn("do-not-show",json.dumps(result))

    def test_invalid_steps(self):
        path = self.root/"plan.json"
        step = {"recipe":"http","inputs":{"port":8080}}
        for steps in [[], [dict(step,id="../bad")], [step,step], [{"recipe":"quality","from":["later"]}],
                      [dict(step,inputs={})], [dict(step,inputs={"port":False})],
                      [dict(step,inputs={"port":8080,"path":42})]]:
            path.write_text(json.dumps({"steps":steps}))
            with self.assertRaises(ValueError):
                workflow.parse(path)

    def test_conflict(self):
        out = self.root/"managed"
        def write(stage):
            (stage/"a").write_text(value)
            (stage/"b").write_text(value)
        value = "original"
        managed.sync(out, {"recipe":"one"}, write, False)
        (out/"b").write_text("private change")
        value = "updated"
        with self.assertRaises(ValueError):
            managed.sync(out, {"recipe":"one"}, write, True)
        self.assertEqual((out/"a").read_text(), "original")
        self.assertEqual((out/"b").read_text(), "private change")
        with self.assertRaises(ValueError):
            managed.sync(out, {"recipe":"two"}, write, True)


if __name__ == "__main__":
    unittest.main()
