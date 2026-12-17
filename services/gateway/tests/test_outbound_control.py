from __future__ import annotations

import asyncio
import threading
from contextlib import suppress

import pytest
from fastapi.testclient import TestClient
from gateway_cases import collect, make_client, parse_events, payload, stream_payload

from app.execution.streaming.engine import StreamingChat
from app.ledger import Ledger
from app.ledger.money import to_micros
from app.main import create_app
from app.providers import FakeProvider
from app.resilience import OutboundDenied
from app.routing.router import build_catalog
from app.schemas import ChatMessage, ChatRequest


class DeniedResilience:
    def __init__(self, code: str) -> None:
        self.code = code

    async def acquire(self, task, provider, model, *, workload):
        raise OutboundDenied(self.code, 1500)

    async def close(self):
        return


def test_shared_rate_limit_releases_reservation_and_returns_retry_after(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    app = create_app(
        ledger=ledger,
        providers={"cheap": FakeProvider("cheap"), "strong": FakeProvider("strong")},
        resilience=DeniedResilience("provider_rate_limited"),
    )
    with TestClient(app) as client:
        response = client.post("/v1/chat/completions", json=payload(scope))

    assert response.status_code == 429
    assert response.headers["Retry-After"] == "2"
    assert ledger.balance(scope)["reserved"] == 0


def test_all_provider_circuits_open_returns_503_without_reservation(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    app = create_app(
        ledger=ledger,
        providers={"cheap": FakeProvider("cheap"), "strong": FakeProvider("strong")},
        resilience=DeniedResilience("provider_circuit_open"),
    )
    with TestClient(app) as client:
        response = client.post("/v1/chat/completions", json=payload(scope))

    assert response.status_code == 503
    assert ledger.balance(scope)["reserved"] == 0


def test_redis_unavailable_fails_closed_and_releases_reservation(ledger, scope, monkeypatch):
    monkeypatch.setenv("OUTBOUND_REDIS_URL", "redis://127.0.0.1:1/0")
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    app = create_app(
        ledger=ledger,
        providers={"cheap": FakeProvider("cheap"), "strong": FakeProvider("strong")},
    )
    with TestClient(app) as client:
        response = client.post("/v1/chat/completions", json=payload(scope))

    assert response.status_code == 503
    assert response.json()["detail"] == "outbound_control_unavailable"
    assert ledger.balance(scope)["reserved"] == 0


def test_breaker_records_failures_and_trace_exposes_fallback_attempts(ledger, scope):
    # Plan 3: an upstream failure cannot heal the circuit. Plan 8: show both attempts.
    results = []

    class Control:
        async def acquire(self, *args, **kwargs):
            return self

        async def finish(self, result):
            results.append(result)

    client = make_client(ledger, scope, cheap=FakeProvider("cheap", fail_times=1))
    client.app.state.resilience = Control()
    response = client.post("/v1/chat/completions", json=payload(scope))
    assert response.status_code == 502
    assert results == [False]
    client = make_client(ledger, scope, cheap=FakeProvider("cheap", fail_times=1))
    response = client.post("/v1/chat/completions", json={**payload(scope), "stream": True})
    import re

    request_id = re.search(r"req_[0-9a-f]{32}", response.text).group()
    trace = client.get(f"/v1/traces/{request_id}").json()
    assert [a["status"] for a in trace["attempts"]] == ["RELEASED", "SETTLED"]
    assert trace["attempts"][1]["settled_micros"] == to_micros(trace["total_cost"])
    assert "scope" not in trace["attempts"][0]


class PausedFallbackLedger:
    def __init__(self, ledger: Ledger) -> None:
        self._ledger = ledger
        self.resume = threading.Event()
        self.reserve_started = threading.Event()

    def reserve(self, **kwargs):
        if kwargs.get("attempt_no") == 2:
            self.reserve_started.set()
            assert self.resume.wait(timeout=5), "fallback was never resumed"
        return self._ledger.reserve(**kwargs)

    def __getattr__(self, name):
        return getattr(self._ledger, name)


@pytest.mark.asyncio
async def test_cancel_during_fallback_reserve_marks_unknown(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    slow = PausedFallbackLedger(ledger)
    chat = StreamingChat(
        ledger=slow,
        providers={
            "cheap": FakeProvider("cheap", fail_times=1),
            "strong": FakeProvider("strong"),
        },
        catalog=build_catalog(),
        request=ChatRequest(
            messages=[ChatMessage(role="user", content="退款多久到账？")],
            metadata={"task": "faq_answer", "scope": scope},
            stream=True,
        ),
        task="faq_answer",
        scope=scope,
        prompt_version="v1",
        max_output_tokens=64,
        currency="CNY",
    )
    await chat.prepare()

    async def consume() -> None:
        async for _ in chat.events():
            pass

    task = asyncio.create_task(consume())
    assert await asyncio.to_thread(slow.reserve_started.wait, 2)

    task.cancel()
    await asyncio.sleep(0)  # Deliver cancellation while reserve is blocked.
    slow.resume.set()
    with suppress(asyncio.CancelledError):
        await task

    assert chat.cleanup_task is not None
    await asyncio.wait_for(chat.cleanup_task, timeout=2)

    attempts = [attempt for attempt in ledger.recover_open_attempts() if attempt.scope == scope]
    assert all(attempt.status != "RESERVED" for attempt in attempts)
    assert any(attempt.status == "UNKNOWN" for attempt in attempts)


@pytest.mark.parametrize(("task", "tier"), [("faq_answer", "cheap"), ("ticket_extract", "strong")])
def test_both_transports_use_the_same_first_attempt_and_budget(ledger, scope, task, tier):
    """GW-3/GW-6: production routing, reservation and settlement do not depend on transport."""
    client = make_client(ledger, scope)
    body = stream_payload(
        scope,
        task,
        max_output_tokens=64,
        session_id=scope,
        force_tier="strong" if tier == "cheap" else "cheap",
    )
    try:
        regular = client.post("/v1/chat/completions", json={**body, "stream": False})
        assert regular.status_code == 200
        events = parse_events(collect(client, body))
        assert [kind for kind, _ in events].count("done") == 1
        done = events[-1][1]
        assert done["incomplete"] is False
        ids = [regular.json()["id"], done["request_id"]]
        assert ids[0] != ids[1]
        with ledger.pool.connection() as conn:
            attempts = conn.execute(
                "SELECT request_id, attempt_no, provider, model, price_version, reserved_micros, "
                "settled_micros, status FROM attempts WHERE scope = %s",
                (scope,),
            ).fetchall()
        assert {a.pop("request_id") for a in attempts} == set(ids)
        assert len(attempts) == 2 and attempts[0] == attempts[1]
        first = attempts[0]
        assert first["attempt_no"] == 1 and first["provider"] == tier
        assert first["status"] == "SETTLED"
        assert 0 < first["settled_micros"] <= first["reserved_micros"]
        balance = ledger.balance(scope)
        assert balance["reserved"] == 0
        assert to_micros(balance["spent"]) == 2 * first["settled_micros"]
        assert balance["spent"] <= balance["limit"]
    finally:
        with ledger.pool.connection() as conn:
            conn.execute("DELETE FROM request_traces WHERE session_id = %s", (scope,))
            conn.execute("DELETE FROM attempts WHERE scope = %s", (scope,))
            conn.execute("DELETE FROM budgets WHERE scope = %s", (scope,))
