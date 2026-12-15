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
parser.add_argument("manifests", nargs="+", type=Path)
args = parser.parse_args()
encoding = tiktoken.get_encoding("o200k_base")


def count(text):
    return len(encoding.encode_ordinary(text))


def cli(*args):
    return subprocess.check_output([sys.executable, str(Path(__file__).with_name("forge.py")), *args],
                                   text=True)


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
