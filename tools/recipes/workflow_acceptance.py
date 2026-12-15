"""End-to-end check of managed consumer updates, composition and failure propagation."""
import argparse
import json
import os
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from http.server import BaseHTTPRequestHandler, HTTPServer
import threading

import engine
import forge
import workflow


class Workflow(unittest.TestCase):
    @patch.dict(os.environ, TESTFORGE_HEADER_TEST="fixture-value-684")
    def test_documented_get(self):
        requests = []

        class Service(BaseHTTPRequestHandler):
            def do_GET(self):
                requests.append((self.path, self.headers.get("x-token"), self.headers.get("X-Other")))
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"id":7}' if len(requests) == 1 else b'{}')

        with tempfile.TemporaryDirectory() as tmp:
            server = HTTPServer(("127.0.0.1", 0), Service)
            self.addCleanup(server.server_close)
            root = Path(tmp)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            self.addCleanup(thread.join)
            self.addCleanup(server.shutdown)
            schema = dict(type="object", required=["id"], properties={"id": {"type": "integer"}})
            ok = {"responses": {"200": {"description": "OK", "content": {"application/json": {"schema": schema}}}}}
            paths = {
                "/api/orders/{id}": {"get": dict(ok, parameters=[
                    dict(name="x-token", **{"in": "header"}, required=True, schema={"type": "string"}),
                    dict(name="id", **{"in": "path"}, required=True, schema={"type": "integer"})])},
                "/api/other": {"post": ok},
                "/api/skipped": {"get": dict(ok, parameters=[
                    dict(name="key", **{"in": "query"}, required=True, schema={"type": "string"})])},
                "/outside": {"get": ok},
            }
            spec = dict(openapi="3.0.3", info=dict(title="Orders", version="1"), paths=paths)
            (root / "spec.json").write_text(json.dumps(spec))
            draft = root / "checks"
            plan = draft / "forge-plan.json"
            out = draft / "results"
            first = forge.main([
                "scenario", "api-explorer", "get", "--out", str(draft), "--run", "--gate",
                "--set", "spec=" + str(root / "spec.json"), "--set", "port=" + str(server.server_port),
                "--set", 'headerEnv={"X-Token":"TESTFORGE_HEADER_TEST","X-Other":"TESTFORGE_HEADER_TEST"}',
                "--set", "basePath=/app", "--set", 'parameters={"id":"7"}', "--set", "maxRequests=5",
                *(["--offline"] if offline else []),
            ])
            self.assertEqual(first["status"], "PASSED", first)
            self.assertEqual(first["steps"][0]["get"], {"checked": 1, "failed": 0, "skipped": 1})
            self.assertEqual(requests, [("/app/api/orders/7", "fixture-value-684", None)])
            for file in draft.rglob("*"):
                if file.is_file() and file.suffix in (".xml", ".json", ".java", ".log"):
                    self.assertNotIn(b"fixture-value-684", file.read_bytes(), str(file))
            report = Path(first["steps"][1]["quality"]["report"]).read_text()
            self.assertIn("1 of 4 documented operations called", report)
            self.assertIn("1 API responses checked", report)
            failure = workflow.pipeline(plan, out, offline=offline, update=True)
            self.assertEqual(failure["stoppedAt"], "api-explorer")
            self.assertEqual(failure["skipped"], ["quality"])
            self.assertEqual(failure["steps"][0]["diagnostic"]["failed"], ["GET /api/orders/{id}"])
            self.assertIn("MISSING_REQUIRED_FIELD", (out / "api-explorer/build/project/contract-guard.json").read_text())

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
