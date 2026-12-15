#!/usr/bin/env python3
"""JSON adapter for the local TestForge recipe engine."""
import argparse
import json
import sys
import xml.etree.ElementTree as ET

import engine


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise ValueError(message)


def main(argv):
    parser = Parser(description=__doc__, allow_abbrev=False)
    actions = parser.add_subparsers(dest="action", required=True)
    for action in ("list", "doctor"):
        actions.add_parser(action)
    for action in ("show", "plan", "prepare", "run"):
        cmd = actions.add_parser(action, allow_abbrev=False)
        cmd.add_argument("recipe", choices=engine.CARDS)
        if action == "show":
            continue
        cmd.add_argument("--out", required=action != "plan", help="fresh consumer directory")
        cmd.add_argument("--port", type=int, help="HTTP on 127.0.0.1")
        cmd.add_argument("--path", help="HTTP GET path, defaults to /health")
        cmd.add_argument("--live-config", help="explicit local service connection, see show")
        cmd.add_argument("--config", help="recipe JSON file, see show")
        cmd.add_argument("--spec", help="bundled OpenAPI 3 JSON")
        cmd.add_argument("--schema", help="bundled JSON Schema")
        cmd.add_argument("--payload", help="sample JSON document")
        cmd.add_argument("--offline", action="store_true", help="Gradle offline mode")
        cmd.add_argument("--demo", action="store_true", help="use repository fixtures")
    args = parser.parse_args(argv)
    if args.action == "list":
        return dict(status="OK", recipes=[dict(id=k, goal=v["goal"], inputs=v["inputs"], live="live" in v)
                                           for k, v in engine.CARDS.items()])
    if args.action == "doctor":
        return engine.doctor()
    if args.action == "show":
        return dict(status="OK", recipe=args.recipe, modules=engine.modules(args.recipe),
                    guide="module-" + args.recipe + "/README.md", **engine.CARDS[args.recipe])
    inputs = {k: v for k, v in vars(args).items()
              if k in ("port", "path", "config", "live_config", "spec", "schema", "payload") and v is not None}
    if args.demo == bool(inputs):
        raise ValueError("Choose either --demo or explicit project inputs")
    return engine.execute(args.action, args.recipe, args.out or "qa-" + args.recipe, inputs, args.offline)


if __name__ == "__main__":
    try:
        result = main(sys.argv[1:])
    except (OSError, ValueError, KeyError, ET.ParseError, RecursionError) as exc:
        result = dict(status="ERROR", detail=str(exc))
    print(json.dumps(dict(version=1, **result)))
    sys.exit(0 if result["status"] in {"OK", "READY", "PLAN", "PREPARED", "DEMO_PASSED", "PASSED"} else 1)
