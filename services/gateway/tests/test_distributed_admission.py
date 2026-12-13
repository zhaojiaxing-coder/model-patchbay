"""docs/16 §3: two gateway instances must share capacity without leaking reservations."""

import asyncio
import os
from contextlib import AsyncExitStack
from uuid import uuid4

import httpx
import pytest

from app.ledger import Ledger
from app.main import create_app
from app.providers import FakeProvider
from app.resilience import RedisResilience


class CountingFake(FakeProvider):
    calls = 0

    async def chat(self, *args, **kwargs):
        self.calls += 1
        return await super().chat(*args, **kwargs)


@pytest.mark.asyncio
async def test_real_gateway_budget_and_redis_barrier(monkeypatch):
    redis_url = os.environ.get("OUTBOUND_TEST_REDIS_URL")
    database = os.environ.get("GATEWAY_TEST_DATABASE_URL")
    if not redis_url or not database:
        pytest.skip("Dedicated Redis and PostgreSQL test databases required")
    scope = "test_" + uuid4().hex
    monkeypatch.setenv("GATEWAY_CHEAP_MODEL", scope)
    providers = [CountingFake(), CountingFake()]
    clients = []
    barrier = asyncio.Barrier(30)

    async def post(number: int):
        await barrier.wait()
        return await clients[number % 2].post(
            "/v1/chat/completions",
            json={
                "messages": [{"role": "user", "content": "退款多久到账？"}],
                "metadata": {"scope": scope, "task": "faq_answer", "idempotency_key": str(number)},
            },
        )

    async with AsyncExitStack() as stack:
        for fake in providers:
            ledger = Ledger(database)
            stack.callback(ledger.close)
            ledger.ensure_budget(scope, 1_000_000, "CNY")
            control = RedisResilience.from_url(redis_url)
            stack.push_async_callback(control.close)
            control.capacity = 10
            control.per_minute = 0.001
            app = create_app(ledger, {"cheap": fake, "strong": fake}, control)
            client = httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url="http://test"
            )
            clients.append(await stack.enter_async_context(client))
        try:
            responses = await asyncio.gather(*(post(i) for i in range(30)))
            statuses = [r.status_code for r in responses]
            assert statuses.count(200) == 10 and statuses.count(429) == 20, statuses
            assert sum(p.calls for p in providers) == 10
            assert all("retry-after" in r.headers for r in responses if r.status_code == 429)
            with ledger.pool.connection() as db:
                result = db.execute(
                    """SELECT b.spent_micros,b.reserved_micros,b.limit_micros,
                       sum(a.settled_micros) AS settled,
                       count(*) FILTER (WHERE a.status='RELEASED') AS released
                       FROM attempts a JOIN budgets b USING(scope)
                       WHERE scope=%s GROUP BY b.scope""",
                    (scope,),
                ).fetchone()
                assert result["released"] == 20 and result["reserved_micros"] == 0
                assert 0 < result["settled"] == result["spent_micros"] <= result["limit_micros"]
        finally:
            with ledger.pool.connection() as db:
                db.execute(
                    "DELETE FROM request_traces WHERE request_id IN "
                    "(SELECT request_id FROM attempts WHERE scope=%s)",
                    (scope,),
                )
                db.execute("DELETE FROM attempts WHERE scope=%s", (scope,))
                db.execute("DELETE FROM idempotency_keys WHERE scope=%s", (scope,))
                db.execute("DELETE FROM budgets WHERE scope=%s", (scope,))
            keys = control._keys("faq_answer", "cheap", scope, "interactive")
            await control.redis.delete(*keys)
