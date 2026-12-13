"""Run only against the isolated two-instance demo, after both manifests are READY."""
import concurrent.futures
import json
import os
import time
import urllib.request


def call(path, data=None, port=18081):
    req = urllib.request.Request(f"http://127.0.0.1:{port}/{path}",
        data=json.dumps(data).encode() if data is not None else None,
        headers={"Content-Type":"application/json","X-KB-Token":os.environ["KB_ADMIN_TOKEN"]})
    with urllib.request.urlopen(req, timeout=15) as response:
        return json.load(response)["data"]


def check(i):
    row = call("api/knowledge/compare", {"text":"人工客服几点下班"}, 18081 + i%2)
    assert not row["degraded"]
    for channel in ("lucene","vector","hybrid"):
        assert all(h["version"].endswith("@"+row["version"]) for h in row[channel])
    return row["version"]


if __name__ == "__main__":
    current = call("api/knowledge")["active"] or None
    for name in ("demo","demo-hours","demo"):
        target=call("internal/knowledge/build/"+name,{})
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            tasks=[pool.submit(check,i) for i in range(20)] if current else []
            start=time.monotonic()
            call("internal/knowledge/activate",{"version":target,"previous":current})
            ms=(time.monotonic()-start)*1000
            assert all(t.result() in (current,target) for t in tasks)
            assert set(pool.map(check,range(10)))=={target}
            print(name,target[:12],round(ms,2),"ms",len(tasks),"concurrent, 10 after switch")
            current=target
