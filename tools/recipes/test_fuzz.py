"""The Schemathesis adapter without Schemathesis: selection, secrets, grouping and verdicts."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import forge
import fuzz
import search
import engine

SPEC = {"openapi": "3.1.0", "servers": [{"url": "https://example.test/v1"}], "paths": {
    "/orders": {"get": {"parameters": [{"name": "offset", "in": "query"}]}, "post": {}},
    "/bills": {"get": {"parameters": [{"$ref": "#/components/parameters/Offset"}]}},
    "/users/me": {"get": {}, "delete": {}},
    "/auth/logout": {"get": {}, "post": {}},
    "/auth/login": {"post": {}},
    "/admin/password-requests": {"get": {}},
}, "components": {"parameters": {"Offset": {"name": "offset", "in": "query"}}}}

# Stands in for st: writes the event stream it is given and keeps its arguments and configuration.
FAKE = """#!/usr/bin/env python3
import os, pathlib, sys
if "--version" in sys.argv:
    print("st, version 4.24.3"); sys.exit()
args = sys.argv
root = pathlib.Path(os.environ["FAKE_ROOT"])
(root / "args").write_text("\\n".join(args))
(root / "toml").write_text(pathlib.Path(args[args.index("--config-file") + 1]).read_text())
events = (root / "events").read_text()
if events:
    pathlib.Path(args[args.index("--report-dir") + 1], "ndjson-1.ndjson").write_text(events)
sys.exit(1)
"""


def scenario(*requests):
    cases, checks, interactions = {}, {}, {}
    for index, (method, path, status, extra) in enumerate(requests):
        ident = "c" + str(index)
        cases[ident] = {"value": dict(method=method, path=path, headers={"Authorization": "Bearer top-secret"},
                                      **extra.get("case", {}))}
        interactions[ident] = {"request": {"method": method, "uri": "http://127.0.0.1:1/v1" + path,
                                           "headers": {"Authorization": ["[Filtered]"]}, **extra.get("request", {})},
                               "response": {"status_code": status}}
        checks[ident] = [{"name": name, "status": "failure", "failure_info": {"failure": {"message": message}}}
                         for name, message in extra.get("failed", {}).items()]
    return {"ScenarioFinished": {"recorder": {"cases": cases, "checks": checks, "interactions": interactions}}}


CRASH = {"not_a_server_error": "Server error", "status_code_conformance": "Undocumented HTTP status code"}
DONE = {"EngineFinished": {"stop_reason": "completed"}}


class Fuzz(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        (self.root / "bin").mkdir()
        st = self.root / "bin/st"
        st.write_text(FAKE)
        st.chmod(0o755)
        (self.root / "openapi.json").write_text(json.dumps(SPEC))
        environment = patch.dict(os.environ, FAKE_ROOT=str(self.root), TESTFORGE_HEADER_AUTH="Bearer top-secret",
                                 PATH=str(self.root / "bin") + os.pathsep + os.environ["PATH"])
        environment.start()
        self.addCleanup(environment.stop)

    def fuzz(self, *events, args=(), tail=""):
        (self.root / "events").write_text("".join(json.dumps(event) + "\n" for event in events) + tail)
        out = self.root / ("out" + str(len(list(self.root.glob("out*")))))
        result = forge.main(["fuzz", "--port", "8123", "--spec", str(self.root / "openapi.json"), "--out", str(out),
                             "--header", "Authorization=TESTFORGE_HEADER_AUTH", *args])
        for path in out.rglob("*"):
            if path.is_file():
                self.assertNotIn("top-secret", path.read_text(), path.name)
        self.assertNotIn("top-secret", json.dumps(result))
        return result, out

    def test_reads_only_and_the_session_survives(self):
        run, skipped = fuzz.select(SPEC, False, [])
        self.assertEqual(run, ["GET /orders", "GET /bills", "GET /users/me", "GET /admin/password-requests"])
        self.assertEqual(skipped["GET /auth/logout"], "session")
        self.assertEqual(skipped["POST /orders"], "write")
        run, skipped = fuzz.select(SPEC, True, ["bills"])
        self.assertIn("POST /orders", run)
        self.assertEqual({k for k, v in skipped.items() if v == "session"},
                         {"DELETE /users/me", "GET /auth/logout", "POST /auth/logout", "POST /auth/login"})
        self.assertEqual(skipped["GET /bills"], "excluded")

    def test_command_and_configuration(self):
        self.fuzz(scenario(("GET", "/orders", 200, {})), DONE, args=["--param", "id=7", "--rate", "100/m"])
        args = (self.root / "args").read_text().split("\n")
        self.assertEqual(args[args.index("-u") + 1], "http://127.0.0.1:8123/v1")
        self.assertEqual([args[i + 1] for i, a in enumerate(args) if a == "--include-method"], ["GET", "HEAD", "OPTIONS"])
        self.assertEqual(args[args.index("--max-redirects") + 1], "0")
        self.assertEqual(args[args.index("--rate-limit") + 1], "100/m")
        self.assertNotIn("top-secret", "\n".join(args))
        toml = (self.root / "toml").read_text()
        self.assertIn('"Authorization" = "${TESTFORGE_HEADER_AUTH}"', toml)
        self.assertIn("unexpected-methods = []", toml)
        self.assertIn('"id" = "7"', toml)
        self.assertIn('include-name = "GET /auth/logout"\nenabled = false', toml)

    def test_one_cause_for_many_operations(self):
        odd = {"case": {"query": {"offset": "9", "made-up": "1"}}, "failed": CRASH}
        result, out = self.fuzz(
            scenario(("GET", "/orders", 500, odd), ("GET", "/bills", 500, odd), ("GET", "/users/me", 500, {"failed": CRASH}),
                     ("GET", "/orders", 503, {"failed": CRASH}), ("GET", "/orders", 200, {}),
                     ("GET", "/bills", 403, {"failed": {"status_code_conformance": "Undocumented HTTP status code"}})), DONE)
        self.assertEqual(result["status"], "FAILED")
        self.assertEqual([(d["cause"], d["operations"]) for d in result["defects"]],
                         [("500 with query offset", 2), ("500 on GET /users/me", 1)])
        self.assertEqual(result["review"], {"not_a_server_error: 503 on GET /orders": 1,
                                            "status_code_conformance: status 403 is not documented": 1})
        self.assertIn('-H "Authorization: $TESTFORGE_HEADER_AUTH"', result["defects"][0]["example"])
        report = json.loads((out / "report.json").read_text())
        self.assertEqual(set(report["defects"][0]["operations"]), {"GET /orders", "GET /bills"})
        self.assertIn("500 with query offset", (out / "report.md").read_text())

    def test_response_values_stay_out(self):
        message = 'Response violates schema\n\n"private name" is not of type "array"\n\nSchema at /a/b:\n\n {}\n\nValue:\n\n "private name"'
        broken = {"failed": {"response_schema_conformance": message}}
        result, out = self.fuzz(scenario(("GET", "/orders", 200, broken), ("GET", "/orders", 422, broken)), DONE)
        self.assertEqual([d["cause"] for d in result["defects"]], ["status 200 at /a/b"])
        self.assertIn("response_schema_conformance: status 422 at /a/b", result["review"])
        self.assertNotIn("private name", (out / "report.md").read_text() + (out / "report.json").read_text())

    def test_green_needs_answers(self):
        result, _ = self.fuzz(scenario(("GET", "/orders", 200, {}), ("GET", "/bills", 404, {})), DONE)
        self.assertEqual((result["status"], result["unreached"]),
                         ("PASSED", {"no such object, pass a real id with --param": 1}))
        result, _ = self.fuzz(scenario(("GET", "/orders", 401, {}), ("GET", "/bills", 403, {})), DONE)
        self.assertEqual((result["status"], result["diagnostic"]["code"]), ("NOT_MEASURED", "AUTH_REJECTED"))
        result, _ = self.fuzz(scenario(("GET", "/orders", 404, {})), DONE)
        self.assertEqual((result["status"], result["diagnostic"]["code"]), ("NOT_MEASURED", "NOTHING_REACHED"))
        result, _ = self.fuzz(scenario(("GET", "/orders", 200, {})), tail='{"ScenarioFin')
        self.assertEqual((result["status"], result["diagnostic"]["code"]), ("NOT_MEASURED", "INCOMPLETE"))
        result, _ = self.fuzz()
        self.assertEqual((result["status"], result["diagnostic"]["code"]), ("ERROR", "TOOL_FAILED"))
        result, _ = self.fuzz(scenario(("GET", "/orders", 200, {}), ("GET", "/orders", 429, {})), DONE)
        self.assertIn("--rate", result["warning"])

    def test_bad_input_sends_nothing(self):
        for args, text in ((["--header", "Authorization=TESTFORGE_HEADER_NONE"], "TESTFORGE_HEADER_NONE"),
                           (["--header", "Cookie=TESTFORGE_HEADER_AUTH"], "headers"), (["--param", "id"], "NAME=VALUE"),
                           (["--rate", "fast"], "--rate"), (["--base-path", "/../x"], "base-path"),
                           (["--exclude", "/"], "No operations")):
            with self.subTest(args=args), self.assertRaisesRegex(ValueError, text):
                self.fuzz(args=args)
        self.assertFalse((self.root / "args").exists())
        with self.assertRaisesRegex(ValueError, "Start the service"):
            forge.main(["fuzz", "--port", "1", "--out", str(self.root / "none")])

    def test_body_is_quoted_for_the_shell(self):
        request = {"method": "POST", "uri": "http://127.0.0.1:1/a?b='c'", "body": {"$base64": "eyJhIjogIml0J3MifQ=="}}
        self.assertEqual(fuzz.curl(request, {}), "curl -i -X POST --data-raw '{\"a\": \"it'\\''s\"}' 'http://127.0.0.1:1/a?b='\\''c'\\'''")

    def test_installs_the_tested_release_once(self):
        calls = []

        def install(command, **options):
            calls.append(command)
            if "venv" in command:
                (self.root / "home/bin").mkdir(parents=True)
                (self.root / "home/bin/st").write_text(FAKE)
            return type("Done", (), dict(returncode=0, stderr=""))()

        with patch.object(fuzz, "cache", lambda: self.root / "home"), patch.object(fuzz.subprocess, "run", install), \
                patch.object(fuzz.shutil, "which", lambda name: "/bin/uv" if name == "uv" else None), \
                patch.object(fuzz, "release", lambda command: None):
            self.assertEqual(fuzz.tool(), (str(self.root / "home/bin/st"), True))
        self.assertIn("schemathesis==4.24.3", calls[-1])
        with patch.object(fuzz, "cache", lambda: self.root / "home"), \
                patch.object(fuzz.shutil, "which", lambda name: None), \
                patch.object(fuzz, "release", lambda command: "4.24.3"):
            self.assertEqual(fuzz.tool(), (str(self.root / "home/bin/st"), False))
        with patch.object(fuzz, "tool", lambda: (None, False)):
            self.assertEqual(self.fuzz()[0]["status"], "BLOCKED")

    def test_find_leads_to_the_tool(self):
        for query in ("fuzz my API", "find bugs in my API", "schemathesis", "найти баги в API", "фаззинг"):
            with self.subTest(query=query):
                self.assertEqual(search.find(engine.CARDS, query, 1)["suggested"][0], "fuzz")
                self.assertEqual(forge.main(["find", query, "--starter"])["matches"][0]["argv"][0], "fuzz")
        self.assertNotIn("suggested", search.find(engine.CARDS, "скрыть параметры URL", 1))
        self.assertNotIn("suggested", search.find(engine.CARDS, "api-fuzz", 1))


if __name__ == "__main__":
    unittest.main()
