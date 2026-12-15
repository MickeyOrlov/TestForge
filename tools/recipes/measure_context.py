"""Optional benchmark. Count visible input text only, using an installed tiktoken."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile

import tiktoken

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("manifests", nargs="*", type=Path)
parser.add_argument("--tasks", action="store_true", help="compare find plus show with find --starter")
args = parser.parse_args()
if bool(args.manifests) == args.tasks:
    parser.error("Provide either manifest paths or --tasks")
encoding = tiktoken.get_encoding("o200k_base")


def count(text):
    return len(encoding.encode_ordinary(text))


def cli(*args):
    return subprocess.check_output([sys.executable, str(Path(__file__).with_name("forge.py")), *args],
                                   text=True)


if args.tasks:
    tasks = json.loads(Path(__file__).with_name("task_queries.json").read_text(encoding="utf-8"))
    rows = []
    for expected, query in tasks.items():
        match = cli("find", query, "--limit", "1")
        starter = cli("find", query, "--starter")
        for answer in (match, starter):
            if json.loads(answer)["matches"][0]["id"] != expected:
                raise ValueError("Unexpected top match for " + query)
        before = count(match) + count(cli("show", expected))
        after = count(starter)
        rows.append(dict(recipe=expected, query=query, findAndShow=before, starter=after))
    before = sum(row["findAndShow"] for row in rows)
    after = sum(row["starter"] for row in rows)
    print(json.dumps(dict(encoding=encoding.name, findAndShow=before, starter=after,
                          reductionPercent=round(100*(before-after)/before, 1),
                          rows=rows), indent=2, ensure_ascii=False))
    sys.exit(0)

catalog = cli("list")
rows = []
for manifest in args.manifests:
    with tempfile.TemporaryDirectory() as tmp:
        raw = manifest.read_bytes()
        (Path(tmp) / manifest.name).write_bytes(raw)
        output = cli("inspect", tmp)
        direct = count(raw.decode() + "\n" + catalog)
        compact = count(output)
        rows.append(dict(manifest=manifest.name, sha256=hashlib.sha256(raw).hexdigest(),
                         stack=json.loads(output)["stack"], manifestTokens=count(raw.decode()),
                         manifestAndList=direct, inspectTokens=compact,
                         reductionPercent=round(100*(direct-compact)/direct, 1)))
print(json.dumps(dict(encoding=encoding.name, catalogTokens=count(catalog), rows=rows), indent=2))
