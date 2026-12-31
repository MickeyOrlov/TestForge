"""The two-user write check against a fake API: the owner's object, the second user's writes, the verdict."""
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch

import engine
import forge
import isolation
import search

SPEC = {"openapi": "3.0.3", "paths": {
    "/items/{id}": {
        "get": {"parameters": [{"name": "id", "in": "path", "required": True, "schema": {"type": "string"}}]},
        "put": {"parameters": [{"name": "id", "in": "path", "required": True, "schema": {"type": "string"}}]},
        "patch": {"parameters": [{"name": "id", "in": "path", "required": True, "schema": {"type": "string"}}]},
        "delete": {"parameters": [{"name": "id", "in": "path", "required": True, "schema": {"type": "string"}}]},
    },
    "/items": {"get": {}, "post": {}},  # no path id: skipped
}}


class FakeAPI(BaseHTTPRequestHandler):
    # Which write methods let the second user through (the vulnerability under test).
    vulnerable = set()
    accept_other = True  # whether "other" is a recognised credential at all
    objects = {}

    def log_message(self, *a):
        pass

    def user(self):
        token = self.headers.get("Authorization", "")
        if token == "Bearer owner-token":
            return "owner"
        if token == "Bearer other-token" and self.accept_other:
            return "other"
        return None

    def reply(self, status, body=None):
        payload = json.dumps(body).encode() if body is not None else b""
        self.send_response(status)
        if payload:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        if payload and self.command != "HEAD":
            self.wfile.write(payload)

    def object_id(self):
        return self.path.rsplit("/", 1)[-1]

    def handle_write(self, method):
        who = self.user()
        if who is None:
            return self.reply(401)
        oid = self.object_id()
        if oid not in self.objects:
            return self.reply(404)
        allowed = who == "owner" or method in self.vulnerable
        if not allowed:
            return self.reply(403)
        if method == "DELETE":
            del self.objects[oid]
            return self.reply(204)
        length = int(self.headers.get("Content-Length") or 0)
        sent = json.loads(self.rfile.read(length) or b"{}")
        self.objects[oid].update(sent)
        return self.reply(200, self.objects[oid])

    def do_GET(self):
        who = self.user()
        if who is None:
            return self.reply(401)
        oid = self.object_id()
        if oid in self.objects:
            return self.reply(200, self.objects[oid])
        return self.reply(404)

    def do_PUT(self):
        self.handle_write("PUT")

    def do_PATCH(self):
        self.handle_write("PATCH")

    def do_DELETE(self):
        self.handle_write("DELETE")


class Isolation(unittest.TestCase):
    def setUp(self):
        FakeAPI.vulnerable = set()
        FakeAPI.accept_other = True
        FakeAPI.objects = {"A1": {"id": "A1", "name": "owner's thing", "note": "private"}}
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), FakeAPI)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        (self.dir / "spec.json").write_text(json.dumps(SPEC))
        env = patch.dict(os.environ, {"TESTFORGE_HEADER_OWNER": "Bearer owner-token",
                                      "TESTFORGE_HEADER_OTHER": "Bearer other-token"})
        env.start()
        self.addCleanup(env.stop)

    def isolation(self, *extra, out="out"):
        target = self.dir / out
        result = forge.main(["isolation", "--port", str(self.port), "--spec", str(self.dir / "spec.json"),
                             "--owner", "Authorization=TESTFORGE_HEADER_OWNER",
                             "--other", "Authorization=TESTFORGE_HEADER_OTHER",
                             "--param", "id=A1", "--out", str(target), *extra])
        for path in target.rglob("*"):
            if path.is_file():
                self.assertNotIn("owner-token", path.read_text())
                self.assertNotIn("other-token", path.read_text())
        self.assertNotIn("owner-token", json.dumps(result))
        return result

    def test_plan_sends_nothing(self):
        result = self.isolation()
        self.assertEqual(result["status"], "PLAN")
        self.assertFalse(result["wrote"])
        self.assertEqual(FakeAPI.objects["A1"]["note"], "private")  # untouched
        self.assertIn("PUT /items/A1", result["probes"])
        self.assertEqual(result["notSent"]["no object id in the path"], 1)  # POST /items

    def test_open_put_is_a_proven_change(self):
        FakeAPI.vulnerable = {"PUT"}
        result = self.isolation("--write", out="put-open")
        self.assertEqual(result["status"], "FAILED")
        put = [o for o in result["open"] if o["operation"] == "PUT /items/A1"]
        self.assertEqual(len(put), 1)
        self.assertIn("changed the first user's object", put[0]["why"])
        self.assertIn('-H "Authorization: $TESTFORGE_HEADER_OTHER"', put[0]["example"])

    def test_open_delete_is_proven_by_disappearance(self):
        FakeAPI.vulnerable = {"DELETE"}
        result = self.isolation("--write", out="del-open")
        self.assertEqual(result["status"], "FAILED")
        self.assertIn("deleted the first user's object", " ".join(o["why"] for o in result["open"]))
        self.assertNotIn("A1", FakeAPI.objects)

    def test_refused_writes_pass(self):
        result = self.isolation("--write", out="closed")
        self.assertEqual(result["status"], "PASSED")
        self.assertEqual(result["open"], [])
        self.assertEqual(set(result["denied"]), {"PUT /items/A1", "PATCH /items/A1", "DELETE /items/A1"})
        self.assertEqual(FakeAPI.objects["A1"]["note"], "private")  # owner's object intact

    def test_rejected_second_user_proves_nothing(self):
        FakeAPI.accept_other = False
        FakeAPI.vulnerable = {"PUT", "DELETE"}
        result = self.isolation("--write", out="noauth")
        self.assertEqual(result["status"], "NOT_MEASURED")
        self.assertEqual(result["diagnostic"]["code"], "AUTH_REJECTED")
        self.assertIn("A1", FakeAPI.objects)  # nothing was deleted

    def test_missing_ids_and_bad_input(self):
        with self.assertRaisesRegex(ValueError, "No write operation"):
            forge.main(["isolation", "--port", str(self.port), "--spec", str(self.dir / "spec.json"),
                        "--owner", "Authorization=TESTFORGE_HEADER_OWNER",
                        "--other", "Authorization=TESTFORGE_HEADER_OTHER", "--out", str(self.dir / "none")])
        with self.assertRaisesRegex(ValueError, "both --owner and --other"):
            forge.main(["isolation", "--port", "1", "--spec", str(self.dir / "spec.json"),
                        "--owner", "Authorization=TESTFORGE_HEADER_OWNER", "--out", str(self.dir / "none2")])

    def test_find_routes_read_and_write_apart(self):
        self.assertEqual(search.find(engine.CARDS, "delete another user's object", 1)["suggested"],
                         ["isolation", "--port", "<port>"])
        self.assertEqual(forge.main(["find", "modify another user's data", "--starter"])["matches"][0]["argv"][0],
                         "isolation")
        self.assertEqual(search.find(engine.CARDS, "read another user's data", 1)["suggested"],
                         ["scenario", "api-explorer", "access"])


if __name__ == "__main__":
    unittest.main()
