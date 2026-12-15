"""Run generated consumers in isolated directories. Invoke explicitly on a trusted checkout."""
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import argparse
import tempfile
import threading
import unittest

import engine


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200 if self.path == "/ready" and self.headers.get("X-Request-Id") else 404)
        self.end_headers()


class Consumers(unittest.TestCase):
    def check_run(self, name, inputs, status):
        with tempfile.TemporaryDirectory() as directory:
            result = engine.execute("run", name, Path(directory) / "qa", inputs, args.offline)
            if result["status"] != status and result.get("log"):
                self.fail(Path(result["log"]).read_text()[-2500:])
            self.assertEqual(result["status"], status, result)
            if status == "FAILED":
                self.assertEqual(result["stage"], "test")
                self.assertTrue(list((Path(result["output"]) / "build/test-results/test").glob("TEST-*.xml")))
            return result

    def test_consumers(self):
        for name in args.demos:
            with self.subTest(name=name):
                self.check_run(name, {}, "DEMO_PASSED")

    def test_http(self):
        with HTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                for path, status in [("/ready", "PASSED"), ("/missing", "FAILED")]:
                    self.check_run("http", dict(port=server.server_port, path=path), status)
            finally:
                server.shutdown()
                thread.join()

    def test_inputs(self):
        spec = engine.ROOT / "docs/examples/api-load/openapi.json"
        result = self.check_run("api-discovery", dict(spec=spec), "PASSED")
        self.assertEqual(result["operations"], 3)
        with tempfile.TemporaryDirectory() as directory:
            doc = Path(directory) / "input.json"
            doc.write_text('{"openapi":"3.0.3","info":{"title":"empty","version":"1"},"paths":{}}')
            self.check_run("api-discovery", dict(spec=doc), "FAILED")
            schema = Path(directory) / "schema.json"
            schema.write_text('{"type":"object","required":["id"]}')
            for payload, status in [('{"id":1}', "PASSED"), ('{}', "FAILED")]:
                doc.write_text(payload)
                self.check_run("contract", dict(schema=schema, payload=doc), status)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--demos", nargs="+", choices=list(engine.CARDS), default=list(engine.CARDS))
    args = parser.parse_args()
    unittest.main(argv=["acceptance"], verbosity=2)
