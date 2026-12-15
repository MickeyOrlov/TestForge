import json
from pathlib import Path
import tempfile
import argparse
import engine
import os
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

HTML = '<!DOCTYPE html><html lang="en"><head><title>Orders</title></head><body><main><h1>Orders</h1></main></body></html>'


class Handler(BaseHTTPRequestHandler):
    session_closed = False

    def reply(self, value):
        body = json.dumps({"value": value}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path == "/session":
            self.rfile.read(int(self.headers["Content-Length"]))
            self.reply({"sessionId":"fixture","capabilities":{"platformName":"Android"}})
        else:
            self.send_error(404)

    def do_DELETE(self):
        if self.path == "/session/fixture":
            Handler.session_closed = True
            self.reply(None)
        else:
            self.send_error(404)

    def do_GET(self):
        if self.path == "/session/fixture/source":
            return self.reply("<screen>Orders</screen>")
        if self.path == "/api/v1/message/sample":
            body = json.dumps(dict(ID="sample", Subject="Receipt", Text="test", HTML="",
                                   To=[{"Address":"qa@example.test"}]))
        elif self.path == "/me" and self.headers.get("Authorization") == "Bearer fixture-only":
            body = "ok"
        elif self.path == "/":
            body = HTML
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json" if body.startswith("{") else "text/html")
        self.end_headers()
        self.wfile.write(body.encode())


def fixtures(root):
    schema = {"formatVersion":2,"schema":"public","tables":[{"name":"orders","columns":[],"foreignKeys":[],"indexes":[]}]}
    for key,value in {
        "devices.json":{"devices":{"pixel":{"platformName":"Android","deviceName":"Pixel","appPackage":"org.example","appActivity":".Main"}}},
        "orders.csv":"ID,STATUS\n42,paid\n",
        "report.txt":"Checks completed",
        "page.html":HTML,
        "junit.xml":'<testsuite name="Shop" tests="1" failures="0" errors="0"><testcase classname="Shop" name="test" time="1"/></testsuite>',
        "audit.json":dict(formatVersion=1, mode="IMPORTED",profile="shop",environment="LOCAL",
                          enabled=True,measured=True,complete=True,healthy=True,
                          jobs=[dict(asset="app",layer="APPLICATION",kind="URL",engine="TESTFORGE",
                                     status="MEASURED",security=dict(measured=True,healthy=True,complete=True))]),
        "k6.json":{"metrics":{"iterations":{"values":{"count":4}},
                             "http_reqs":{"values":{"count":4,"rate":2}},
                             "http_req_duration":{"type":"trend","values":{"p(95)":50,"max":100},
                                                  "thresholds":{"p(95)<300":{"ok":True}}}}},
        "api.json": (engine.ROOT / "docs/examples/api-load/openapi.json").read_text(),
        "response.json": {"status":"UP"},
        "order.feature": "Scenario: submit\n Given order ${id}",
        "before.json":{"id":1},"after.json":{"id":2},
        "schema1.json": schema,"schema2.json":schema,
        "records.json":[{"channel":"orders","key":"paid","value":{"id":42}}],
        "urls.txt":"https://example.test/a?token=sample",
    }.items():
        (root/key).write_text(value if isinstance(value,str) else json.dumps(value))

def run(root, args, port):
    fixtures(root)
    matrix = root / "devices.json"
    device = json.loads(matrix.read_text())
    device["hubUrl"] = f"http://127.0.0.1:{port}"
    matrix.write_text(json.dumps(device))
    errors = []

    def check(name, sample, expected="PASSED", live=False):
        label = name + ("-live" if live else "") + ("-negative" if expected == "FAILED" else "")
        config = root / (label + ".json")
        config.write_text(json.dumps(sample))
        inputs = {"live_config" if live else "config": config}
        result = engine.execute("run", name, root / label, inputs, args.offline)
        print(label, result["status"], flush=True)
        if result["status"] != expected or (expected == "FAILED" and not result.get("junit")):
            print((root / label / "gradle.log").read_text()[-1300:], flush=True)
            errors.append(label)

    negative = {
        "api-explorer": {"status": 418}, "auth": {"status": 403},
        "db": {"expected": "pending"}, "faults": {"allowed": ["other:5432"]},
        "flow": {"path": ["new", "sent"]}, "load": {"maxP95": 1},
        "kafka": {"key": "missing"}, "rabbitmq": {"channel": "absent"},
        "mail": {"subject": "missing"}, "mock": {"actual": "/unmatched"},
        "quality": {"minTests": 3}, "security-audit": {"profile": "other"},
        "state": {"targets": ["other"]}, "web": {"path": "/missing"},
        "web-playwright": {"contains": "missing"},
    }
    for name in args.names or engine.CARDS:
        card = engine.CARDS[name]
        if "sample" not in card:
            continue
        sample = dict(card["sample"])
        if "port" in sample:
            sample["port"] = port
        check(name, sample)
        if name == "mobile-appium":
            check(name, card["live"]["sample"], live=True)
            if not Handler.session_closed:
                errors.append("Appium session cleanup")
        if name in negative:
            check(name, dict(sample, **negative[name]), "FAILED")
    if errors:
        raise AssertionError(errors)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("names", nargs="*")
    os.environ["TESTFORGE_ROLE_TOKEN"] = "fixture-only"
    with tempfile.TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            run(Path(tmp), parser.parse_args(), server.server_port)
        finally:
            server.shutdown()
            thread.join()
