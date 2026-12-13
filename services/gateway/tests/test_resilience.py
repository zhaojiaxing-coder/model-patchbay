from __future__ import annotations

import asyncio
import os
import uuid

import pytest

from app.resilience import OutboundDenied, RedisResilience


def client_pair() -> tuple[RedisResilience, RedisResilience]:
    url = os.getenv("OUTBOUND_TEST_REDIS_URL")
    if not url:
        pytest.skip("OUTBOUND_TEST_REDIS_URL is required for shared Redis integration tests")
    return RedisResilience.from_url(url), RedisResilience.from_url(url)


@pytest.mark.asyncio
async def test_two_gateways_share_one_atomic_token_bucket() -> None:
    first, second = client_pair()
    for client in (first, second):
        client.capacity = 10
        client.per_minute = 0.001
    provider = f"test-{uuid.uuid4().hex}"

    async def try_call(index: int) -> bool:
        client = first if index % 2 else second
        try:
            permit = await client.acquire("faq_answer", provider, "bucket", workload="evaluation")
            await permit.finish(None)
            return True
        except OutboundDenied:
            return False

    try:
        outcomes = await asyncio.gather(*(try_call(i) for i in range(30)))
        assert outcomes.count(True) == 10
        assert outcomes.count(False) == 20
    finally:
        await first.close()
        await second.close()


@pytest.mark.asyncio
async def test_shared_breaker_allows_one_half_open_probe() -> None:
    first, second = client_pair()
    for client in (first, second):
        client.capacity = 100
        client.per_minute = 60_000
        client.minimum_calls = 10
        client.failure_ratio = 0.5
        client.window_ms = 10_000
        client.cooldown_ms = 100
        client.ttl_ms = 40_000
    provider = f"test-{uuid.uuid4().hex}"

    try:
        permits = [
            await (first if i % 2 else second).acquire(
                "faq_answer", provider, "breaker", workload="evaluation"
            )
            for i in range(10)
        ]
        for permit in permits[:5]:
            await permit.finish(False)
        for permit in permits[5:]:
            await permit.finish(True)
        with pytest.raises(OutboundDenied, match="provider_circuit_open"):
            await second.acquire("faq_answer", provider, "breaker", workload="evaluation")

        await asyncio.sleep(0.12)
        probe = await first.acquire("faq_answer", provider, "breaker", workload="evaluation")
        with pytest.raises(OutboundDenied, match="provider_circuit_open"):
            await second.acquire("faq_answer", provider, "breaker", workload="evaluation")
        await probe.finish(True)

        recovered = await second.acquire("faq_answer", provider, "breaker", workload="evaluation")
        await recovered.finish(None)
    finally:
        await first.close()
        await second.close()
