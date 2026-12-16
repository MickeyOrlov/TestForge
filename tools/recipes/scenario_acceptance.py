"""Verify every scenario plan. --execute runs non-live variants against local examples."""
import argparse
from http.server import HTTPServer
import json
import os
from pathlib import Path
import shutil
import tempfile
import threading

import engine
import forge
import project_acceptance as examples
import scenarios


class Service(examples.Handler):
    def do_GET(self):
        if self.path in ("/orders/42", "/orders/missing"):
            found = self.path == "/orders/42"
            self.send_response(200 if found else 404)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"id":42}' if found else b'{"error":"missing"}')
        elif self.path == "/admin":
            self.send_error(403)
        elif self.path == "/api/v1/message/confirmation":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(dict(ID="confirmation", Subject="Confirm address", Text="test", HTML="",
                                            To=[{"Address": "new@example.test"}])).encode())
        elif self.path in ("/products", "/cart", "/checkout", "/health", "/ready", "/live"):
            self.send_response(200)
            self.send_header("Content-Type", "text/html")
            self.end_headers()
            self.wfile.write(b'<button type="submit">Pay</button>')
        else:
            super().do_GET()


def inputs(root):
    examples.fixtures(root)
    for source, targets in {
        "page.html": ["form.html", "errors.html"],
        "api.json": ["openapi.json", "v1.json", "v2.json", "orders.json", "billing.json"],
        "urls.txt": ["gateway.txt", "service.txt"],
        "orders.csv": ["after.csv"],
        "schema1.json": ["primary.json", "replica.json"],
        "k6.json": ["normal.json", "peak.json"],
        "junit.xml": ["unit.xml", "integration.xml"],
        "report.txt": ["build.txt", "tests.txt"],
        "response.json": ["error.json", "security-response.json"],
    }.items():
        for dest in targets:
            shutil.copyfile(root / source, root / dest)
    (root / "before.csv").write_text("ID,STATUS\n42,pending\n")
    for profile in ("public", "internal"):
        audit = json.loads((root / "audit.json").read_text())
        audit.update(profile=profile)
        (root / (profile + ".json")).write_text(json.dumps(audit))
    devices = json.loads((root / "devices.json").read_text())
    devices["devices"]["tablet"] = dict(devices["devices"]["pixel"], deviceName="tablet")
    (root / "devices.json").write_text(json.dumps(devices))
    for name in ("kafka", "rabbitmq"):
        records = [dict(channel=channel, key=key, value={"id": 42})
                   for channel, key in [("orders", "paid"), ("orders", "sent"), ("billing", "paid")]]
        (root / (name + "-records.json")).write_text(json.dumps(records))
    (root / "schema.json").write_text('{"type":"object","required":["id"]}')
    for name in ("previous", "current", "payload", "stock"):
        (root / (name + ".json")).write_text('{"id":42}')
    spec = json.loads((root / "openapi.json").read_text())
    order = {"parameters": [{"name": "id", "in": "path", "required": True, "schema": {"type": "string"}}],
             "responses": {code: {"description": code, "content": {"application/json": {
                 "schema": {"type": "object", "required": [key], "properties": {key: {"type": "string"}}}}}}
                 for code, key in [("200", "id"), ("404", "error")]}}
    spec["paths"]["/orders/{id}"] = {"get": order}
    (root / "openapi.json").write_text(json.dumps(spec))
    (root / "found.json").write_text('{"id":"42"}')
    (root / "missing.json").write_text('{"error":"missing"}')


def check(root, name, key, port, execute=False, offline=False):
    app = root / name / key
    args = ["scenario", name, key, "--out", str(app)]
    if name in {"auth", "web-playwright", "mail", "http", "web"}:
        args += ["--set", "port=" + str(port)]
    draft = forge.main(args)
    inputs(app)
    if name == "contract-monitor":
        (app / "billing.json").write_text('{"id":7}')
    plan = forge.main(draft["validate"])
    assert plan["status"] == "PLAN" and len(plan["steps"]) == len(scenarios.describe(name)[key]["cases"])
    if execute and not draft["live"]:
        result = forge.main(draft["run"] + (["--offline"] if offline else []))
        if result["status"] != "PASSED":
            step = result["steps"][-1]
            if step.get("log"):
                print(Path(step["log"]).read_text()[-1200:])
            raise AssertionError(step)
        return result["executed"]
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--variants-only", action="store_true", help="skip the first case covered by consumer suites")
    parser.add_argument("names", nargs="*")
    args = parser.parse_args()
    os.environ["TESTFORGE_ROLE_TOKEN"] = "fixture-only"
    with HTTPServer(("127.0.0.1", 0), Service) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            for name in args.names or engine.CARDS:
                for i, key in enumerate(scenarios.describe(name)):
                    with tempfile.TemporaryDirectory() as tmp:
                        run = args.execute and (not args.variants_only or i > 0)
                        count = check(Path(tmp), name, key, server.server_port, run, args.offline)
                        print(name, key, "PASSED" if count else "PLAN", count, flush=True)
        finally:
            server.shutdown()
            thread.join()
