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
            self.assertEqual(first["steps"][0]["unsentHeaders"], ["X-Other"])
            self.assertEqual(first["steps"][0]["bodiesChecked"], 1)
            self.assertNotIn("warning", first["steps"][0])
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

    @patch.dict(os.environ, TESTFORGE_HEADER_KEY="fixture-key-684", TESTFORGE_HEADER_OWNER="fixture-owner-684",
                TESTFORGE_HEADER_OTHER="fixture-other-684", TESTFORGE_HEADER_BAD="fixture-bad-684")
    def test_access(self):
        """An API that declares neither its credentials nor its bodies, as FastAPI middleware leaves it."""
        class Service(BaseHTTPRequestHandler):
            unknown = 401

            def log_message(self, *args):
                pass

            def do_GET(self):
                user = {"fixture-owner-684": "owner", "fixture-other-684": "other"}.get(self.headers.get("X-User"))
                if self.path == "/health":
                    status, body = 200, b'{"status":"ok"}'
                elif self.headers.get("X-Key") != "fixture-key-684" or not user:
                    status, body = self.unknown, b'{"detail":"account_required"}'
                elif self.path == "/leaky/7" or self.path == "/list" or user == "owner":
                    status, body = 200, b'{"id":7,"note":"fixture-note-684"}'
                elif self.path == "/empty/7":
                    status, body = 200, b"[]"
                else:
                    status, body = 404, b'{"detail":"not found"}'
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(body)

        with tempfile.TemporaryDirectory() as tmp:
            server = HTTPServer(("127.0.0.1", 0), Service)
            self.addCleanup(server.server_close)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            self.addCleanup(thread.join)
            self.addCleanup(server.shutdown)
            root = Path(tmp)
            untyped = {"200": {"description": "OK", "content": {"application/json": {"schema": {}}}}}
            by_id = dict(responses=untyped, parameters=[
                dict(name="id", **{"in": "path"}, required=True, schema={"type": "integer"})])
            paths = {"/health": {"get": dict(responses=untyped)},
                     "/list": {"get": dict(responses=untyped)}, "/safe/{id}": {"get": by_id},
                     "/empty/{id}": {"get": by_id}, "/leaky/{id}": {"get": by_id}}
            spec = root / "spec.json"

            def run(name, scenario, routes, **values):
                spec.write_text(json.dumps(dict(openapi="3.1.0", info=dict(title="Notes", version="1"),
                                                paths={k: paths[k] for k in routes})))
                values = dict(spec=str(spec), port=server.server_port, scope="/", parameters={"id": "7"},
                              headerEnv={"X-Key": "TESTFORGE_HEADER_KEY", "X-User": "TESTFORGE_HEADER_OWNER"}, **values)
                options = [part for key, value in values.items() for part in
                           ("--set", key + "=" + (value if isinstance(value, str) else json.dumps(value)))]
                result = forge.main(["scenario", "api-explorer", scenario, "--out", str(root / name), "--run",
                                     *options, *(["--offline"] if offline else [])])
                return result["status"], result["steps"][0]

            # Credentials the spec does not declare are named, not silently dropped.
            status, step = run("unsent", "get", ["/list", "/safe/{id}"])
            self.assertEqual((status, step["diagnostic"]["code"]), ("FAILED", "AUTH_REJECTED"))
            self.assertEqual(step["diagnostic"]["unsentHeaders"], ["X-Key", "X-User"])
            self.assertIn("sendUndeclaredHeaders", step["diagnostic"]["action"])
            # A green run over a spec without schemas says what it did not compare.
            status, step = run("untyped", "get", ["/list", "/safe/{id}"], sendUndeclaredHeaders=True)
            self.assertEqual((status, step["bodiesChecked"]), ("PASSED", 0))
            self.assertIn("Only status codes", step["warning"])

            other = {"X-User": "TESTFORGE_HEADER_OTHER"}
            status, step = run("closed", "access", ["/health", "/list", "/safe/{id}", "/empty/{id}"], otherHeaderEnv=other)
            self.assertEqual(status, "PASSED", step)
            self.assertEqual(step["access"], {"denied": 1, "not proven, empty body": 1})
            status, step = run("open", "access", ["/list", "/safe/{id}", "/leaky/{id}"], otherHeaderEnv=other)
            self.assertEqual((status, step["diagnostic"]["code"]), ("FAILED", "ACCESS_OPEN"))
            self.assertEqual(step["diagnostic"]["failed"], ["GET /leaky/{id}"])
            # Bad credentials are refused everywhere but on public routes, which must not read as isolation.
            for code in (401, 403):
                Service.unknown = code
                status, step = run("bad" + str(code), "access", ["/health", "/list", "/safe/{id}"],
                                   otherHeaderEnv={"X-User": "TESTFORGE_HEADER_BAD"})
                self.assertEqual((status, step["diagnostic"]["code"]), ("FAILED", "ACCESS_NOT_PROVEN"))
            for file in root.rglob("*"):
                if file.is_file() and file.suffix in (".xml", ".json", ".java", ".log"):
                    self.assertNotIn(b"-684", file.read_bytes(), str(file))

    @patch.dict(os.environ, TESTFORGE_QUERY_TEST="fixture-query-684",
                TESTFORGE_HEADER_TEST="fixture-header-684", TESTFORGE_ALLOW_PUT="0")
    def test_http_json_cases(self):
        requests = []

        class Service(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                requests.append((self.command, self.path, self.headers.get("X-Token")))
                self.send_response(404)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"detail":"fixture-body-684"}')

            do_PUT = do_GET

        with tempfile.TemporaryDirectory() as tmp:
            server = HTTPServer(("127.0.0.1", 0), Service)
            self.addCleanup(server.server_close)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            self.addCleanup(thread.join)
            self.addCleanup(server.shutdown)
            root = Path(tmp)
            item = dict(id="missing", path="/orders", status=404, json={"detail": "fixture-body-684"},
                        queryEnv={"q": "TESTFORGE_QUERY_TEST"}, headerEnv={"X-Token": "TESTFORGE_HEADER_TEST"})
            cases = [item, dict(item, id="body", json={"detail": "changed"}),
                     dict(item, id="status", status=200), dict(item, id="blocked", method="PUT")]
            draft = forge.main(["scenario", "http", "json", "--out", str(root / "checks"),
                                "--set", "port=" + str(server.server_port), "--set", "allowPut=true",
                                "--set", "cases=" + json.dumps(cases)])
            result = forge.main(draft["run"] + (["--offline"] if offline else []))
            self.assertEqual(result["status"], "FAILED")
            self.assertEqual(requests, [("GET", "/orders?q=fixture-query-684", "fixture-header-684")] * 3)
            self.assertCountEqual(result["steps"][0]["diagnostic"]["failed"], ["body", "status", "blocked"])
            for part in ("query", "header", "body"):
                marker = "fixture-" + part + "-684"
                self.assertNotIn(marker, json.dumps(result))
                for file in root.rglob("*"):
                    if file.suffix in (".xml", ".log", ".html") and file.is_file():
                        self.assertNotIn(marker.encode(), file.read_bytes(), str(file))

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
            repo = consumer / ".local-maven"
            self.assertFalse(list(repo.rglob("*-javadoc.jar")))
            self.assertFalse(list(repo.rglob("*-sources.jar")))
            repo.rename(consumer / "missing-repo")
            repaired = engine.rerun(consumer, offline)
            self.assertEqual(repaired["status"], "PASSED", repaired)
            self.assertEqual(repaired["repair"], "publish-local")
            self.assertIn("project customization", test.read_text())
            repeat = engine.rerun(consumer, offline)
            self.assertNotIn("repair", repeat)
            self.assertGreater(repeat["executed"], 0)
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
