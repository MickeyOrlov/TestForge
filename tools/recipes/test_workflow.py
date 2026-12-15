import json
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
        queries = {
            "a11y": "проверить доступность страницы",
            "api-codegen": "generate an OpenAPI client",
            "api-discovery": "список операций OpenAPI",
            "api-explorer": "validate JSON response against OpenAPI",
            "api-fuzz": "скрыть параметры URL",
            "auth": "проверить авторизацию API",
            "contract": "проверить контракт API",
            "contract-monitor": "compare message shapes",
            "data": "создать тестовые данные",
            "db": "проверить значение в PostgreSQL",
            "db-contract": "сравнить снимки БД",
            "faults": "check toxiproxy routes",
            "flow": "verify transitions",
            "gherkin": "resolve cucumber variables",
            "http": "проверить доступность API",
            "kafka": "прочитать сообщение из Кафки",
            "load": "нагрузочное тестирование",
            "mail": "проверить тему письма",
            "mobile-appium": "select Android device",
            "mock": "match WireMock request",
            "quality": "проверить отчёт JUnit",
            "rabbitmq": "AMQP queue",
            "reporting": "сводка отчётов",
            "security": "check HTTP security headers",
            "security-audit": "аудит безопасности",
            "state": "проверить теги состояния",
            "web": "прогреть страницу",
            "web-playwright": "проверить видимость элемента на странице",
        }
        self.assertEqual(set(queries), set(forge.engine.CARDS))
        self.assertEqual(set(queries), set(search.TASKS))
        with patch("discovery.inspect_project", side_effect=AssertionError):
            for name, query in queries.items():
                with self.subTest(recipe=name):
                    for text in (query, name, "module-" + name):
                        hit = forge.main(["find", text, "--limit", "1"])["matches"][0]
                        self.assertEqual(hit["id"], name)
                        self.assertEqual(forge.main(hit["next"].split())["recipe"], name)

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
