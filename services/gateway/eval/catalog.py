"""Generate the immutable deployment catalog consumed by the Java task API."""

import hashlib
import json
import os
from pathlib import Path

from app.config import settings

from . import remote
from .identity import digest, validate_samples
from .run import load_conversations

ROOT = Path(__file__).resolve().parent
DATA = {"seed": ROOT / "datasets/seed", "business_contracts": ROOT / "datasets/business"}


def catalog() -> dict:
    runtime = remote.runtime()
    runtime["executor"] = digest(*[p.read_text() for p in sorted(ROOT.glob("*.py"))])
    kb = ROOT.parents[1] / "business/src/main/resources/faq/knowledge.tsv"
    result = {
        "gateway_compare": runtime,
        "business_replay": {
            **runtime,
            "business": digest(os.getenv("EVAL_API", "http://127.0.0.1:8080")),
            "kb": hashlib.sha256(kb.read_bytes()).hexdigest(),
            "budget": str(settings.business_budget),
        },
    }
    for alias, path in DATA.items():
        samples = load_conversations(path, None)
        validate_samples(samples)
        result[alias] = {
            "files": [
                [p.name, hashlib.sha256(p.read_bytes()).hexdigest()]
                for p in sorted(path.glob("*.jsonl"))
            ],
            "turns": {
                split: sum(len(c.user_turns) for c in samples if split in ("all", c.split))
                for split in ("all", "dev", "holdout")
            },
        }
    return result


if __name__ == "__main__":
    print(json.dumps(catalog(), sort_keys=True))
