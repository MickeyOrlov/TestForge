"""Read-only project hints. Never import project code, read .env or contact a service."""
import json
import os
from pathlib import Path
import re

import engine

SKIP = {"node_modules", "vendor", "build", "dist", "target", "out", "venv", "__pycache__", "coverage"}
MANIFESTS = {"package.json", "pom.xml", "build.gradle", "build.gradle.kts", "libs.versions.toml",
             "pyproject.toml", "requirements.txt", "Pipfile", "compose.yaml", "compose.yml",
             "docker-compose.yml", "docker-compose.yaml", "go.mod", "Cargo.toml"}
RULES = {
    "FastAPI": (r"fastapi", ["http", "api-discovery"]),
    "Next.js": (r"next", ["web-playwright", "a11y"]),
    "Spring Boot": (r"spring-boot(?:-[\w-]+)?|org\.springframework\.boot", ["http", "quality"]),
    "PostgreSQL": (r"postgres(?:ql)?|psycopg[23]?|asyncpg|pg", ["db", "db-contract"]),
    "RabbitMQ": (r"rabbitmq|amqplib|aio[-_]pika|pika|spring-boot-starter-amqp|spring-rabbit", ["rabbitmq"]),
    "Kafka": (r"kafka|kafkajs|kafka-clients|spring-kafka|aiokafka|confluent-kafka", ["kafka"]),
    "Playwright": (r"playwright|@playwright/test", ["web-playwright"]),
    "Appium": (r"appium|io\.appium", ["mobile-appium"]),
    "Mailpit": (r"mailpit", ["mail"]),
    "WireMock": (r"wiremock", ["mock"]),
    "Cucumber": (r"cucumber|io\.cucumber", ["gherkin"]),
    "React": (r"react", ["web-playwright", "a11y"]),
    "Express": (r"express", ["http"]),
    "Django": (r"django", ["http"]),
    "Flask": (r"flask", ["http"]),
}


def manifest(path):
    text = path.read_text(encoding="utf-8")
    if path.name == "package.json":
        data = json.loads(text)
        if not isinstance(data, dict):
            raise ValueError("Invalid package manifest")
        return "\n".join(key for group in ("dependencies", "devDependencies", "peerDependencies")
                         if isinstance(data.get(group), dict) for key in data[group])
    text = re.sub(r"<!--.*?-->", "", text, flags=re.S)
    return "\n".join(line.split("#", 1)[0] for line in text.splitlines()
                     if not line.lstrip().startswith("//"))


def inspect_project(directory):
    root = Path(directory).resolve(strict=True)
    if not root.is_dir():
        raise ValueError("Expected project directory")
    found, recipes, warnings, specs = {}, {}, [], []
    visited = 0
    truncated = False
    for folder, dirs, names in os.walk(root):
        base = Path(folder)
        dirs[:] = sorted(d for d in dirs if not d.startswith(".") and d not in SKIP
                         and not (base / d).is_symlink() and not (base / d / ".testforge.json").exists())
        if len(base.relative_to(root).parts) >= 5:
            truncated |= bool(dirs)
            dirs.clear()
        visited += 1
        if visited > 1000:
            truncated = True
            break
        for filename in sorted(names):
            if filename not in MANIFESTS and filename not in {"openapi.json", "swagger.json", "openapi.yaml", "openapi.yml"}:
                continue
            path = base / filename
            rel = str(path.relative_to(root))
            if path.is_symlink() or not path.is_file():
                continue
            try:
                if path.stat().st_size > 2_000_000:
                    warnings.append(rel)
                    continue
                if filename not in MANIFESTS:
                    found.setdefault("OpenAPI", []).append(rel)
                    for name in ("api-discovery", "api-codegen", "api-explorer"):
                        recipes.setdefault(name, []).append(rel)
                    if filename.endswith(".json"):
                        engine.inputs_for("api-discovery", {"spec": path})
                        specs.append(rel)
                    continue
                text = manifest(path)
            except (ValueError, OSError, RecursionError):
                warnings.append(rel)
                continue
            for stack, (pattern, names_for_stack) in RULES.items():
                if stack == "Next.js" and filename != "package.json":
                    continue
                if re.search(r"(?<![\w-])(?:" + pattern + r")(?![\w-])", text, re.I):
                    found.setdefault(stack, []).append(rel)
                    for name in names_for_stack:
                        recipes.setdefault(name, []).append(rel)

    steps, missing = [], {}
    for name in sorted(engine.CARDS):
        config = root / ".testforge" / (name + ".json")
        if "fields" in engine.CARDS[name] and not config.parent.is_symlink() and not config.is_symlink() and config.is_file():
            recipes.setdefault(name, []).append(str(config.relative_to(root)))
            try:
                if config.stat().st_size > 1_000_000:
                    raise ValueError()
                data = json.loads(config.read_text(encoding="utf-8"))
                fields = engine.CARDS[name]["fields"]
                if not isinstance(data, dict) or set(data) != set(fields):
                    raise ValueError()
                for key, kind in fields.items():
                    if kind in ("file", "openapi"):
                        if not isinstance(data[key], str) or not (config.parent / data[key]).is_file():
                            raise ValueError()
                    else:
                        engine.project.validate(key, data[key], kind, config.parent, engine.bundled)
            except (OSError, ValueError, RecursionError):
                warnings.append(str(config.relative_to(root)))
                missing[name] = ["valid config and referenced files"]
                continue
            steps.append({"recipe": name, "inputs": {"config": str(config.relative_to(root))}})
        elif name == "api-discovery" and len(specs) == 1:
            steps.append({"recipe": name, "inputs": {"spec": specs[0]}})
        elif name in recipes:
            missing[name] = (["port"] if name == "http" else
                             list(engine.CARDS[name].get("fields", engine.CARDS[name]["inputs"])))
    return dict(status="OK", stack=sorted(found), recommended=sorted(recipes),
                evidence={k: sorted(set(v))[:4] for k, v in recipes.items()},
                ready=len(steps), scope="input candidates only; validate with pipeline --plan",
                missing=missing, pipeline={"steps": steps}, unreadable=warnings[:10], truncated=truncated)
