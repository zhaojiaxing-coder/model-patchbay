"""Kill real Worker subprocesses at durable boundaries on a private local broker."""

import asyncio
import json
import os
import subprocess
import sys
import time
from contextlib import ExitStack
from pathlib import Path
from uuid import uuid4

import httpx
import psycopg

from app.config import settings
from app.main import build_providers
from app.providers import FakeProvider
from eval import worker
from eval.identity import digest


def crash(point: str, target: str) -> None:
    original = worker.api
    seen = 0

    async def checkpoint(client, path, operation, **body):
        nonlocal seen
        if target in path and operation == "progress":
            seen += 1
            if point == "before_progress" and seen == 1:
                os._exit(81)
        result = await original(client, path, operation, **body)
        if target in path:
            if point == "after_claim" and operation == "claim" and result["claimed"]:
                os._exit(81)
            if point == "after_progress" and operation == "progress" and seen == 3:
                os._exit(81)
            if point == "before_ack" and operation == "complete":
                os._exit(81)
        return result

    worker.api = checkpoint
    asyncio.run(worker.main())


def stop(proc: subprocess.Popen) -> None:
    if proc.poll() is None:
        proc.terminate()
        proc.wait(timeout=10)


def verify_ledger(report: dict) -> int:
    observations = report["observations"]
    scopes = list(
        {
            "eval_" + digest("gateway", report["run_id"], row["conversation"])
            for row in observations
        }
    )
    with psycopg.connect(settings.database_url) as db:
        budgets = db.execute(
            """SELECT count(*),sum(spent_micros),sum(reserved_micros),
                      bool_and(spent_micros+reserved_micros<=limit_micros)
               FROM budgets WHERE scope=ANY(%s)""",
            (scopes,),
        ).fetchone()
        attempts = db.execute(
            "SELECT request_id,settled_micros FROM attempts WHERE scope=ANY(%s)",
            (scopes,),
        ).fetchall()
    assert budgets == (14, report["known_micros"], 0, True)
    assert len(attempts) == len(observations)
    assert dict(attempts) == {row["request"]: row["micros"] for row in observations}
    return len(attempts)


def run(client: httpx.Client) -> None:
    endpoint = "/api/evaluations"
    jobs = {}
    for point in ("after_claim", "before_progress", "after_progress", "before_ack"):
        payload = {
            "type": "gateway_compare",
            "idempotencyKey": str(uuid4()),
            "config": {"dataset": "seed", "split": "dev", "profile": "rule"},
        }
        job = client.post(endpoint, json=payload).raise_for_status().json()["data"]
        job_id = job["jobId"]
        jobs[point] = job
        command = [sys.executable, str(Path(__file__).resolve()), point, job_id]
        result = subprocess.run(command, timeout=35, check=False)
        assert result.returncode == 81, (point, result.returncode)
        snapshot = client.get(job["statusUrl"]).raise_for_status().json()["data"]
        assert snapshot["status"] == (
            "SUCCEEDED" if point == "before_ack" else "RUNNING"
        )
        assert (
            snapshot["progress"].get("turns", 0)
            == {
                "after_claim": 0,
                "before_progress": 0,
                "after_progress": 3,
                "before_ack": 42,
            }[point]
        )
        print(
            point, snapshot["status"], snapshot["progress"], file=sys.stderr, flush=True
        )
    with ExitStack() as stack:
        for _ in range(2):
            proc = subprocess.Popen([sys.executable, "-m", "eval.worker"])
            stack.callback(stop, proc)
        deadline = time.monotonic() + 110
        output = {}
        for point, job in jobs.items():
            while True:
                final = client.get(job["statusUrl"]).raise_for_status().json()["data"]
                if final["status"] == "SUCCEEDED":
                    break
                assert final["status"] != "FAILED" and time.monotonic() < deadline, (
                    final
                )
                time.sleep(1)
            assert final["claimNo"] == (1 if point == "before_ack" else 2)
            report = client.get(final["reportUrl"]).raise_for_status().json()["data"]
            assert report["run_id"] == job["runId"]
            assert report["cost_complete"] and report["reserved_micros"] == 0
            assert report["provider_mode"] == "fake" and report["n_turns"] == 42
            rows = report["observations"]
            assert (
                len({(row["conversation"], row["turn"]) for row in rows})
                == len(rows)
                == 42
            )
            output[point] = {
                "job": job["jobId"],
                "run": job["runId"],
                "claims": final["claimNo"],
                "turns": len(rows),
                "attempts": verify_ledger(report),
                "known_micros": report["known_micros"],
                "reserved_micros": report["reserved_micros"],
            }
        assert len({r["known_micros"] for r in output.values()}) == 1
    for job in jobs.values():
        assert (
            client.get(job["reportUrl"]).raise_for_status().json()["data"]["run_id"]
            == job["runId"]
        )
    print(json.dumps(output, indent=2))


if __name__ == "__main__":
    if not (
        __debug__
        and os.environ.get("PATCHBAY_FAKE_DEMO") == "1"
        and worker.API == "http://127.0.0.1:18084"
        and os.getenv("EVAL_MQ_HOST", "127.0.0.1") == "127.0.0.1"
        and os.getenv("EVAL_MQ_PORT") == "5684"
        and all(isinstance(p, FakeProvider) for p in build_providers().values())
    ):
        raise SystemExit(
            "Requires isolated local FakeProvider and dedicated drill broker"
        )
    if len(sys.argv) == 3:
        crash(*sys.argv[1:])
    else:
        with httpx.Client(base_url=worker.API, timeout=10, trust_env=False) as api:
            run(api)
