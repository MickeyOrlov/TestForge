"""Named project checks built on the existing recipe inputs and pipeline runner."""
import json
from pathlib import Path

import engine
import starters

# Each case overrides only the fields that differ from the card. Inputs are
# editable and versioned separately from generated Java builds.
def case(goal, **values):
    return {"goal": goal, "cases": {"check": values}}


def series(goal, **cases):
    return {"goal": goal, "cases": cases}


def live(name, goal=None, **values):
    return dict(case(goal or engine.CARDS[name]["live"]["goal"], **values), live=True)


SCENARIOS = {
    "a11y": {
        "page": case("Run axe on one self-contained HTML capture"),
        "validation": series("Check a form before and after validation",
                             form=dict(html="form.html"), errors=dict(html="errors.html")),
    },
    "api-codegen": {
        "client": case("Generate and compile one client"),
        "migration": series("Check client generation on both API versions independently",
                            old=dict(spec="v1.json"), new=dict(spec="v2.json")),
    },
    "api-discovery": {
        "catalog": case("Index a bundled API specification"),
        "services": series("Require operations in two service catalogs",
                           orders=dict(spec="orders.json"), billing=dict(spec="billing.json")),
    },
    "api-explorer": {
        "response": case("Validate one captured JSON response"),
        "get": live("api-explorer"),
        "access": live("api-explorer", "Check that a second user cannot GET the first user's objects by ID",
                       headerEnv={"Authorization": "TESTFORGE_HEADER_OWNER"},
                       otherHeaderEnv={"Authorization": "TESTFORGE_HEADER_OTHER"}, sendUndeclaredHeaders=True),
        "outcomes": series("Check success and not-found bodies for one documented operation",
                           found=dict(operation="GET /orders/{id}", response="found.json"),
                           missing=dict(operation="GET /orders/{id}", status=404, response="missing.json")),
    },
    "api-fuzz": {
        "redact": case("Mask query values and user info in saved URLs"),
        "logs": series("Sanitize two separate sets of captured URLs",
                       gateway=dict(urls="gateway.txt"), service=dict(urls="service.txt")),
    },
    "auth": {
        "identity": case("Check the role token on the current-user endpoint"),
        "least-privilege": series("Check allowed and forbidden GETs with the same test role",
                                  allowed={}, forbidden=dict(path="/admin", status=403)),
    },
    "contract": {
        "payload": case("Check a payload against JSON Schema"),
        "compatibility": series("Validate previous and current payloads against the same schema",
                                previous=dict(payload="previous.json"), current=dict(payload="current.json")),
    },
    "contract-monitor": {
        "shape": case("Compare event shapes before and after a release"),
        "consumers": series("Compare two consumer captures with the producer baseline",
                            billing=dict(current="billing.json"), stock=dict(current="stock.json")),
    },
    "data": {
        "order": case("Render a unique order reference"),
        "account": case("Render a namespaced account fixture", template="%{tenant}%-%{user}%@example.test",
                        variables={"tenant": "qa", "user": "sample"}),
    },
    "db": {
        "export": case("Find the expected value in a CSV export"),
        "postgres": live("db"),
        "lifecycle": series("Check expected status in two exports independently",
                            before=dict(csv="before.csv", expected="pending"), after=dict(csv="after.csv")),
    },
    "db-contract": {
        "schema": case("Check for schema drift against a v2 baseline"),
        "replicas": series("Compare primary and replica snapshots to a shared baseline",
                           primary=dict(current="primary.json"), replica=dict(current="replica.json")),
    },
    "faults": {
        "route": case("Preflight one Toxiproxy route"),
        "dependencies": case("Validate named database and cache routes before a test",
                             routes={"db": "postgres:5432", "cache": "redis:6379"},
                             allowed=["postgres:5432", "redis:6379"]),
    },
    "flow": {
        "delivery": case("Verify the expected order delivery path"),
        "refund": case("Verify a refund path and terminal state",
                       edges={"paid": "refunding", "refunding": "refunded"},
                       path=["paid", "refunding", "refunded"]),
    },
    "gherkin": {
        "resolve": case("Resolve variables in one feature"),
        "examples": series("Render a feature for two example IDs",
                           first=dict(variables={"id": "1"}), second=dict(variables={"id": "2"})),
    },
    "http": {
        "health": case("Require HTTP 200 on the health route"),
        "json": case(engine.CARDS["http"]["json"]["goal"]),
        "probes": series("Check readiness and liveness separately",
                         ready=dict(path="/ready"), alive=dict(path="/live")),
    },
    "kafka": {
        "capture": case("Match key and payload in captured topic records"),
        "event": live("kafka"),
        "fanout": series("Check the same reference on two captured topics",
                         order={}, billing=dict(channel="billing")),
    },
    "load": {
        "budget": case("Check thresholds and p95 in a saved k6 summary"),
        "profiles": series("Apply separate latency budgets to normal and peak runs",
                           normal=dict(summary="normal.json"), peak=dict(summary="peak.json", maxP95=700)),
    },
    "mail": {
        "receipt": case("Verify delivery metadata on a known Mailpit message"),
        "confirmation": case("Check the confirmation subject and intended recipient",
                             id="confirmation", recipient="new@example.test", subject="Confirm"),
    },
    "mobile-appium": {
        "matrix": case("Resolve a named device without creating a session"),
        "screen": live("mobile-appium"),
        "devices": series("Resolve phone and tablet entries from the same matrix",
                          phone={}, tablet=dict(device="tablet")),
    },
    "mock": {
        "route": case("Match a captured GET against the expected stub"),
        "routes": series("Check collection and item paths independently",
                         collection={}, item=dict(expected="/orders/42", actual="/orders/42")),
    },
    "quality": {
        "suite": case("Gate a saved JUnit suite against its minimum count"),
        "suites": series("Gate unit and integration test reports separately",
                         unit=dict(junit="unit.xml"), integration=dict(junit="integration.xml")),
    },
    "rabbitmq": {
        "capture": case("Match an exchange and routing key in captured records"),
        "event": live("rabbitmq"),
        "routing": series("Require two routing keys for the same order reference",
                          payment={}, shipment=dict(key="sent")),
    },
    "reporting": {
        "summary": case("Index one text report and write a summary"),
        "handoff": series("Index build and test evidence in separate manifests",
                          build=dict(report="build.txt"), tests=dict(report="tests.txt")),
    },
    "security": {
        "response": case("Apply passive checks to a saved success response"),
        "errors": case("Review a captured JSON error body and supplied headers", status=400, body="error.json"),
    },
    "security-audit": {
        "report": case("Require a healthy measured audit for one profile"),
        "profiles": series("Gate separate public and internal audit files",
                           public=dict(profile="public", audit="public.json"),
                           internal=dict(profile="internal", audit="internal.json")),
    },
    "state": {
        "target": case("Resolve a fixture state tag in the allowed set"),
        "returns": case("Check a refund fixture against allowed return states",
                        tags=["state:refunded", "tenant:shop"], targets=["returned", "refunded"]),
    },
    "web": {
        "home": case("Warm up the local home page"),
        "journey": series("Require successful page loads for a checkout journey",
                          product=dict(path="/products"), cart=dict(path="/cart")),
    },
    "web-playwright": {
        "heading": case("Verify visible heading text in Chromium"),
        "action": case("Check the visible submit action on a checkout page",
                       path="/checkout", selector="button[type=submit]", contains="Pay"),
    },
}


def describe(name):
    return {key: dict(goal=item["goal"], live=item.get("live", False), cases=list(item["cases"]))
            for key, item in SCENARIOS[name].items()}


def override(values, options, file_fields):
    for option in options:
        key, sep, raw = option.partition("=")
        if not sep or key not in values:
            raise ValueError("Expected field=value for one of " + ", ".join(values))
        value = raw if isinstance(values[key], str) else json.loads(raw)
        if type(value) is not type(values[key]) or value == "":
            raise ValueError("Invalid value for " + key)
        # Paths supplied on the command line belong to the caller, even when
        # the generated plan lives in a separate application subdirectory.
        values[key] = str(Path(value).resolve()) if key in file_fields else value


def create(name, variant, out, options, gate):
    if not variant:
        if out or options or gate:
            raise ValueError("Choose a scenario before supplying options")
        return dict(status="OK", recipe=name, scenarios=describe(name))
    item = SCENARIOS[name].get(variant)
    if not item:
        raise ValueError("Choose a scenario for " + name + " from " + ", ".join(SCENARIOS[name]))
    if gate and name == "quality":
        raise ValueError("The quality scenario already gates saved results")
    is_live = item.get("live", False)
    card = engine.CARDS[name]
    if is_live:
        card = card["live"]
    if name == "http" and variant == "json":
        card = card["json"]
    files, steps, supply = {}, [], set()
    for label, defaults in item["cases"].items():
        ident = name if len(item["cases"]) == 1 else name + "-" + label
        args, templates, _ = starters.draft(name, is_live, variant)
        values = next(iter(templates.values())) if templates else args
        values.update(defaults)
        file_fields = {k for k, kind in card.get("fields", {}).items() if kind in ("file", "openapi")}
        if not templates and name != "http":
            file_fields = set(values)
        override(values, options, file_fields)
        if templates:
            for field, kind in card["fields"].items():
                if kind in ("file", "openapi"):
                    supply.add(values[field])
                else:
                    engine.project.validate(field, values[field], kind, Path("."), engine.bundled)
            if card["fields"].get("cases") == "httpCases":
                engine.project.check_put(values)
            filename = ident + (".live.json" if is_live else ".json")
            files[filename] = values
            args = {"live_config" if is_live else "config": filename}
        elif name == "http":
            engine.inputs_for(name, args)
        else:
            supply.update(values.values())
        steps.append(dict(id=ident, recipe=name, inputs=args))
    if gate:
        steps.append({"recipe": "quality", "from": [s["id"] for s in steps]})
    files["forge-plan.json"] = {"steps": steps}
    if set(files).intersection(supply):
        raise ValueError("Input file collides with generated configuration")
    info = dict(recipe=name, scenario=variant, goal=item["goal"], live=is_live,
                usage=card.get("usage", card["goal"]))
    if not out:
        return dict(status="PLAN", templates=files, supply=sorted(supply), **info)
    return dict(starters.write_draft(out, files, supply, {name: info["usage"]}), **info)
