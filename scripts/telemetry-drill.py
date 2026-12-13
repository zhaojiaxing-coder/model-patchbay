"""docs/16 §4: isolated ASGI measurements, FakeProvider only, no production scopes."""

import asyncio
import json
import math
import os
import time
from contextlib import closing
from uuid import uuid4

import httpx

from app.ledger import Ledger
from app.main import create_app
from app.providers import FakeProvider, StreamEvent
from app.telemetry import registry


class Delayed(FakeProvider):
    async def stream(self, messages, model, **kwargs):
        yield StreamEvent(kind="delta", visible=False)
        await asyncio.sleep(0.08)
        async for event in super().stream(messages, model, **kwargs):
            yield event


def value(name, **labels):
    return registry.get_sample_value("gateway_" + name, labels) or 0


async def exercise(db: Ledger) -> dict:
    scopes = ["test_" + uuid4().hex for _ in range(2)]
    for scope in scopes:
        db.ensure_budget(scope, 1_000_000, "CNY")
    providers = {"cheap": FakeProvider("cheap"), "strong": FakeProvider("strong")}
    app = create_app(ledger=db, providers=providers)
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:

        async def call(scope, stream=False):
            start = time.perf_counter()
            response = await client.post(
                "/v1/chat/completions",
                json={
                    "messages": [{"role": "user", "content": "退款多久到账？"}],
                    "stream": stream,
                    "metadata": {"scope": scope, "task": "faq_answer"},
                },
            )
            response.raise_for_status()
            if stream:
                done = json.loads(response.text.split("event: done\ndata: ")[1])
                return done
            return round((time.perf_counter() - start) * 1000, 3)

        try:
            for _ in range(5):
                await call(scopes[0])
            durations = sorted([await call(scopes[0]) for _ in range(50)])
            result = {
                "n": len(durations),
                "p95_ms": durations[math.ceil(0.95 * len(durations)) - 1],
            }
            lock_start = value("budget_lock_seconds_sum")
            pool_start = value("pool_wait_seconds_sum")
            with db.pool.connection() as blocker:
                blocker.execute("SELECT 1 FROM budgets WHERE scope=%s FOR UPDATE", (scopes[0],))
                pending = asyncio.create_task(call(scopes[0]))
                async with asyncio.timeout(5):
                    while True:
                        with db.pool.connection() as check:
                            row = check.execute(
                                "SELECT count(*) AS n FROM pg_stat_activity "
                                "WHERE datname=current_database() "
                                "AND %s=ANY(pg_blocking_pids(pid))",
                                (blocker.info.backend_pid,),
                            ).fetchone()
                        if row["n"] > 0:
                            break
                        await asyncio.sleep(0.01)
                result["control_ms"] = await call(scopes[1])
                await asyncio.sleep(0.1)
                assert not pending.done()
            result["blocked_ms"] = await pending
            result["lock_sum_ms"] = round(1000 * (value("budget_lock_seconds_sum") - lock_start), 3)
            result["pool_sum_ms"] = round(1000 * (value("pool_wait_seconds_sum") - pool_start), 3)
            assert result["lock_sum_ms"] >= 100
            providers["cheap"] = Delayed()
            done = await call(scopes[0], True)
            assert not done["incomplete"]
            labels = dict(provider=done["provider"], model=done["model"])
            assert value("first_token_latency_seconds_count", **labels) == 1
            result["ttft_ms"] = round(1000 * value("first_token_latency_seconds_sum", **labels), 3)
            result["provider_first_ms"] = round(
                1000 * value("upstream_first_seconds_sum", provider=done["provider"]), 3
            )
            assert result["ttft_ms"] >= result["provider_first_ms"] >= 80
            providers["cheap"] = FakeProvider(fail_times=1)
            assert (await call(scopes[0], True))["fallback_used"]
            assert db.reserved_total(scopes) == 0
            providers["cheap"] = FakeProvider(fail_after_chunks=1)
            broken = await call(scopes[0], True)
            assert broken["incomplete"] and not broken["fallback_used"]
            result["pending_micros"] = db.reserved_total(scopes)
            assert result["pending_micros"] > 0
            with db.pool.connection() as conn:
                assert conn.execute(
                    "SELECT bool_and(spent_micros+reserved_micros<=limit_micros) AS ok "
                    "FROM budgets WHERE scope=ANY(%s)",
                    (scopes,),
                ).fetchone()["ok"]
            return result
        finally:
            await app.state.resilience.close()
            with db.pool.connection() as conn:
                conn.execute(
                    "DELETE FROM request_traces WHERE request_id IN (SELECT request_id "
                    "FROM attempts WHERE scope=ANY(%s))",
                    (scopes,),
                )
                conn.execute("DELETE FROM attempts WHERE scope=ANY(%s)", (scopes,))
                conn.execute("DELETE FROM budgets WHERE scope=ANY(%s)", (scopes,))


if __name__ == "__main__":
    if not __debug__ or os.environ.get("PATCHBAY_FAKE_DEMO") != "1":
        raise SystemExit("Requires dedicated local test database")
    with closing(Ledger(os.environ["GATEWAY_TEST_DATABASE_URL"])) as ledger:
        print(json.dumps(asyncio.run(exercise(ledger)), indent=2))
