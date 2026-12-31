#!/usr/bin/env python3
"""JSON adapter for the local TestForge recipe engine."""
import argparse
import json
import sys
import xml.etree.ElementTree as ET

from pathlib import Path

import engine
import diagnostics
import installation
import discovery
import workflow
import search
import starters
import scenarios
import feedback
import fuzz
import isolation


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise ValueError(message)


def pairs(items):
    if not all(item.partition("=")[0] and item.partition("=")[2] for item in items):
        raise ValueError("Expected NAME=VALUE")
    return dict(item.split("=", 1) for item in items)


def main(argv):
    parser = Parser(description=__doc__, allow_abbrev=False)
    actions = parser.add_subparsers(dest="action", required=True)
    actions.add_parser("list")
    cmd = actions.add_parser("install", help="connect an application to this checkout", allow_abbrev=False)
    cmd.add_argument("directory")
    cmd.add_argument("--agent", action="append", choices=installation.AGENTS)
    cmd.add_argument("--dry-run", action="store_true")
    cmd.add_argument("--local", action="store_true", help="bundle committed HEAD inside the project")
    cmd.add_argument("--update", action="store_true")
    cmd = actions.add_parser("find", help="find recipes by task in English or Russian", allow_abbrev=False)
    cmd.add_argument("query", nargs="+")
    cmd.add_argument("--limit", type=int)
    cmd.add_argument("--starter", action="store_true", help="include editable inputs and run arguments")
    cmd = actions.add_parser("scenario", help="list or draft named project checks", allow_abbrev=False)
    cmd.add_argument("recipe", choices=engine.CARDS)
    cmd.add_argument("variant", nargs="?")
    cmd.add_argument("--out")
    cmd.add_argument("--set", dest="overrides", action="append", default=[])
    cmd.add_argument("--run", action="store_true", help="execute a new scenario after writing it")
    cmd.add_argument("--offline", action="store_true", help="use cached Gradle dependencies")
    cmd.add_argument("--gate", action="store_true")
    cmd = actions.add_parser("init", help="write a draft project pipeline", allow_abbrev=False)
    cmd.add_argument("recipes", nargs="+", choices=engine.CARDS)
    cmd.add_argument("--out", required=True)
    cmd.add_argument("--gate", action="store_true", help="collect JUnit results in a quality step")
    cmd.add_argument("--live", action="append", default=[], choices=[k for k, v in engine.CARDS.items() if "live" in v])
    cmd = actions.add_parser("inspect", help="optionally detect project stack and inputs")
    cmd.add_argument("directory", nargs="?", default=".")
    cmd.add_argument("--write", action="store_true", help="create forge-plan.json at the project root")
    cmd = actions.add_parser("doctor")
    cmd.add_argument("recipe", nargs="?", choices=engine.CARDS)
    cmd.add_argument("--live", action="store_true")
    cmd = actions.add_parser("rerun")
    cmd.add_argument("out")
    cmd.add_argument("--offline", action="store_true")
    cmd = actions.add_parser("pipeline")
    cmd.add_argument("file")
    cmd.add_argument("--out")
    cmd.add_argument("--plan", action="store_true")
    cmd.add_argument("--offline", action="store_true")
    cmd.add_argument("--update", action="store_true")
    cmd = actions.add_parser("ci")
    cmd.add_argument("--quick", action="store_true")
    cmd.add_argument("--offline", action="store_true")
    cmd = actions.add_parser("isolation", help="can a second user change or delete the first user's objects", allow_abbrev=False)
    cmd.add_argument("--port", type=int, required=True, help="API on 127.0.0.1")
    cmd.add_argument("--spec", help="OpenAPI 3 file or URL path, defaults to /openapi.json of the service")
    cmd.add_argument("--base-path", help="prefix before the documented paths, defaults to servers in the spec")
    cmd.add_argument("--owner", action="append", default=[], metavar="NAME=TESTFORGE_HEADER_VAR", help="first user's headers")
    cmd.add_argument("--other", action="append", default=[], metavar="NAME=TESTFORGE_HEADER_VAR", help="second user's headers")
    cmd.add_argument("--param", action="append", default=[], metavar="NAME=VALUE", help="an object id the first user owns")
    cmd.add_argument("--write", action="store_true", help="actually send the writes. Changes data: use a disposable service")
    cmd.add_argument("--timeout", type=int, default=30, help="seconds per request")
    cmd.add_argument("--out", default="qa-isolation")
    cmd = actions.add_parser("fuzz", help="find defects in a local API with Schemathesis", allow_abbrev=False)
    cmd.add_argument("--port", type=int, required=True, help="API on 127.0.0.1")
    cmd.add_argument("--spec", help="OpenAPI 3 file or URL path, defaults to /openapi.json of the service")
    cmd.add_argument("--base-path", help="prefix before the documented paths, defaults to servers in the spec")
    cmd.add_argument("--header", action="append", default=[], metavar="NAME=TESTFORGE_HEADER_VAR")
    cmd.add_argument("--param", action="append", default=[], metavar="NAME=VALUE", help="real value for a parameter")
    cmd.add_argument("--exclude", action="append", default=[], metavar="TEXT", help="skip operations containing TEXT")
    cmd.add_argument("--write", action="store_true", help="also send POST, PUT, PATCH, DELETE. Changes data")
    cmd.add_argument("--examples", type=int, default=50, help="generated cases per operation")
    cmd.add_argument("--rate", help="request limit, for example 100/m")
    cmd.add_argument("--seed", type=int, default=1)
    cmd.add_argument("--timeout", type=int, default=600, help="seconds")
    cmd.add_argument("--out", default="qa-fuzz")
    for action in ("show", "plan", "prepare", "run"):
        cmd = actions.add_parser(action, allow_abbrev=False)
        cmd.add_argument("recipe", choices=engine.CARDS)
        if action == "show":
            continue
        cmd.add_argument("--out", required=action != "plan", help="fresh consumer directory")
        if action != "plan":
            cmd.add_argument("--update", action="store_true", help="refresh a managed consumer")
        cmd.add_argument("--port", type=int, help="HTTP on 127.0.0.1")
        cmd.add_argument("--path", help="HTTP GET path, defaults to /health")
        cmd.add_argument("--live-config", help="explicit local service connection, see show")
        cmd.add_argument("--config", help="recipe JSON file, see show")
        cmd.add_argument("--spec", help="bundled OpenAPI 3 JSON or YAML")
        cmd.add_argument("--schema", help="bundled JSON Schema")
        cmd.add_argument("--payload", help="sample JSON document")
        cmd.add_argument("--offline", action="store_true", help="Gradle offline mode")
        cmd.add_argument("--demo", action="store_true", help="use repository fixtures")
    args = parser.parse_args(argv)
    if args.action == "install":
        installer = installation.install_local if args.local else installation.install
        return installer(args.directory, args.agent, args.dry_run, args.update)
    if args.action == "find":
        limit = args.limit if args.limit is not None else (1 if args.starter else 3)
        result = search.find(engine.CARDS, " ".join(args.query), limit)
        if args.starter:
            for hit in result["matches"]:
                name = hit["id"]
                if hit["next"].startswith("fuzz "):
                    hit["argv"] = result["suggested"]
                    hit["usage"] = ("Start the API on a disposable stand first. Add --header Authorization=TESTFORGE_HEADER_AUTH, "
                                    "--param name=real-id and, only when its data may change, --write.")
                    continue
                if hit["next"].startswith("isolation "):
                    hit["argv"] = result["suggested"]
                    hit["usage"] = ("Give the first user's headers with --owner, the second user's with --other, the owner's "
                                    "object ids with --param name=id, and --write to send on a disposable stand.")
                    continue
                variant = result["suggested"][2] if result.get("suggested", [])[:2] == ["scenario", name] else None
                live = name == "api-explorer" and variant in ("get", "access")
                starters.enrich(hit, live, "json" if variant == "json" else None)
                if variant == "access":
                    item = scenarios.SCENARIOS[name][variant]
                    hit["goal"] = item["goal"]
                    hit.pop("livePlan")
                    for template in hit["templates"].values():
                        template.update(item["cases"]["check"])
                hit["variants"] = list(scenarios.SCENARIOS[name])
        return result
    if args.action == "scenario":
        if args.run and not args.out:
            raise ValueError("Supply a fresh --out directory for --run")
        if args.offline and not args.run:
            raise ValueError("Use --offline with --run")
        draft = scenarios.create(args.recipe, args.variant, args.out, args.overrides, args.gate)
        if not args.run:
            return draft
        root = Path(args.out)
        result = workflow.pipeline(root / "forge-plan.json", root / "results", offline=args.offline)
        return dict(result, scenario=args.variant, recipe=args.recipe)
    if args.action == "isolation":
        return isolation.run(args.port, args.out, args.spec, args.base_path, pairs(args.owner), pairs(args.other),
                             pairs(args.param), args.write, args.timeout)
    if args.action == "fuzz":
        return fuzz.run(args.port, args.out, args.spec, args.base_path, pairs(args.header), pairs(args.param),
                        args.exclude, args.write, args.examples, args.rate, args.seed, args.timeout)
    if args.action == "init":
        return starters.initialize(args.recipes, args.out, args.gate, args.live)
    if args.action == "list":
        return dict(status="OK", recipes=[dict(id=k, goal=v["goal"], inputs=v["inputs"], live="live" in v)
                                           for k, v in engine.CARDS.items()])
    if args.action == "doctor":
        if args.live and "live" not in engine.CARDS.get(args.recipe, {}):
            raise ValueError("Select a recipe with live mode")
        return diagnostics.check(engine.ROOT, args.recipe, args.live)
    if args.action == "inspect":
        result = discovery.inspect_project(args.directory)
        if args.write:
            path = Path(args.directory) / "forge-plan.json"
            if not result["ready"]:
                raise ValueError("No candidate inputs found. Use inspect without --write for missing inputs")
            with path.open("x") as stream:
                json.dump(result["pipeline"], stream, indent=2)
            result["file"] = str(path)
        return result
    if args.action == "ci":
        return workflow.ci(args.offline, args.quick)
    if args.action == "rerun":
        return engine.rerun(args.out, args.offline)
    if args.action == "pipeline":
        if not args.out and not args.plan:
            raise ValueError("--out required unless using --plan")
        return workflow.pipeline(args.file, args.out or ".", args.plan, args.offline, args.update)
    if args.action == "show":
        return dict(status="OK", recipe=args.recipe, modules=engine.modules(args.recipe),
                    guide="module-" + args.recipe + "/README.md", scenarios=scenarios.describe(args.recipe),
                    troubleshoot=feedback.HINTS[args.recipe],
                    **engine.CARDS[args.recipe])
    inputs = {k: v for k, v in vars(args).items()
              if k in ("port", "path", "config", "live_config", "spec", "schema", "payload") and v is not None}
    if args.demo == bool(inputs):
        raise ValueError("Choose either --demo or explicit project inputs")
    return engine.execute(args.action, args.recipe, args.out or "qa-" + args.recipe, inputs, args.offline, getattr(args, "update", False))


if __name__ == "__main__":
    try:
        result = main(sys.argv[1:])
    except (OSError, ValueError, KeyError, ET.ParseError, RecursionError) as exc:
        code = ("MISSING_INPUT" if isinstance(exc, FileNotFoundError) else
                "OUTPUT_EXISTS" if isinstance(exc, FileExistsError) else
                "IO_ERROR" if isinstance(exc, OSError) else "INVALID_INPUT")
        result = dict(status="ERROR", detail=str(exc), diagnostic=dict(code=code))
    print(json.dumps(dict(version=1, **result)))
    sys.exit(0 if result["status"] in {"OK", "INSTALLED", "DRAFT", "READY", "PLAN", "PREPARED", "DEMO_PASSED", "PASSED"} else 1)
