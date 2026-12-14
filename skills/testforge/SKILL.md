---
name: testforge
description: Prepare isolated TestForge QA projects or run a loopback HTTP check, OpenAPI catalog or JSON Schema validation with the local checkout.
---

Set TF to the absolute path of this checkout. From the application workspace run
`python3 "$TF/tools/recipes/forge.py" list` and `show <id>`. Read only that card's
example if you need to change the generated Java. Use a fresh output directory.

- HTTP 200 on an existing local service — `run http --port 8080 --path /health --out qa-http`.
- Operation catalog from trusted bundled JSON — `run api-discovery --spec openapi.json --out qa-api`.
- Check a sample against a schema — `run contract --schema schema.json --payload sample.json --out qa-contract`.
- For cards without project inputs, use `prepare <id> --demo --out qa-demo`.
  Adapt the generated fixture to the product using the linked example, then
  run `"$TF/gradlew" -p qa-demo test`. Review the target before using external services.

Use `plan` in place of `run` for a dry run. Read status first. DEMO_PASSED,
PREPARED and NOT_MEASURED never establish product quality. Give the user
the executed count and evidence paths. Keep input copies and logs private.
