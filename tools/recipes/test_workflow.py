import json
from pathlib import Path
import tempfile
import unittest

import forge
import managed
import workflow


class Workflows(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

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
