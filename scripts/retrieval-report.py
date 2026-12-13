"""Single-threaded, fixed-k offline comparison via the business API."""
import hashlib
import json
import math
import os
import statistics
import urllib.request
from pathlib import Path

root = Path(__file__).resolve().parents[1] / "docs/evidence"
queries = (root / "queries.tsv").read_bytes()
url = os.getenv("EVAL_API", "http://127.0.0.1:18081") + "/api/knowledge/compare"


def retrieve(text):
    req = urllib.request.Request(url, data=json.dumps({"text": text}).encode(),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=10) as res:
        row = json.load(res)["data"]
    assert not row["degraded"]
    return row


def score(ids, gold):
    ranks = [i for i, doc in enumerate(dict.fromkeys(ids[:3]), 1) if doc in gold]
    return len(ranks)/len(gold), int(bool(ranks)), 1/ranks[0] if ranks else 0, int(not ids)


def run():
    assert score(["x", "b", "b"], {"a","b"}) == (0.5, 1, 0.5, 0)
    assert score([], {"a"}) == (0, 0, 0, 1)
    version = retrieve("预热")["version"]
    rows, families = [], {}
    for line in queries.decode().splitlines():
        split, family, labels, q = line.split("\t")
        assert families.setdefault(family, split) == split
        row = retrieve(q)
        assert version == row["version"]
        ids = {k: [h["id"][4:] for h in row[k] if k != "vector" or h["score"] >= .65]
               for k in ("keyword", "lucene", "vector", "hybrid")}
        rows.append(dict(split=split, family=family, query=q, gold=[] if labels == "-" else
                         labels.split(","), rankings=ids, micros=row["micros"]))
    summary = []
    for split in ("dev", "holdout"):
        group = [r for r in rows if r["split"] == split]
        for channel in rows[0]["rankings"]:
            positive = [score(r["rankings"][channel], r["gold"]) for r in group if r["gold"]]
            negative = [int(bool(r["rankings"][channel])) for r in group if not r["gold"]]
            fields = {"vector":["embedding","vector"],
                      "hybrid":["lucene","embedding","vector","fusion"]}.get(channel,[channel])
            times = sorted(sum(r["micros"][k] for k in fields) for r in group)
            summary.append(dict(split=split,channel=channel,answerable=len(positive),
                unrelated=len(negative),recall_hit_mrr_reject=[round(statistics.mean(x),4)
                for x in zip(*positive)],false_hits=sum(negative),
                p50_us=statistics.median(times),p95_us=times[math.ceil(.95*len(times))-1]))
    print(json.dumps(dict(version=version,sha256=hashlib.sha256(queries).hexdigest(),
                          summary=summary,rows=rows),ensure_ascii=False,indent=2))


if __name__ == "__main__":
    run()
