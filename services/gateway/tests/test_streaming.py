from __future__ import annotations

import asyncio
import json
import threading
import time
from contextlib import suppress

import pytest
from fastapi.testclient import TestClient

from app.ledger import Ledger
from app.main import create_app
from app.money import to_micros
from app.providers import FakeProvider, ProviderError, StreamEvent
from app.router import build_catalog
from app.schemas import ChatMessage, ChatRequest
from app.streaming import StreamingChat


class SequenceProvider:
    name = "sequence"

    def __init__(self, events: list[StreamEvent], error: BaseException | None = None):
        self.events = events
        self.error = error

    async def chat(self, messages, model, **kwargs):
        raise NotImplementedError

    async def stream(self, messages, model, **kwargs):
        for event in self.events:
            yield event
        if self.error is not None:
            raise self.error


def make_client(
    ledger: Ledger,
    scope: str,
    *,
    cheap=None,
    strong=None,
) -> TestClient:
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    app = create_app(
        ledger=ledger,
        providers={
            "cheap": cheap or FakeProvider("cheap"),
            "strong": strong or FakeProvider("strong"),
        },
    )
    return TestClient(app)


def payload(scope: str, task: str = "faq_answer", **metadata):
    return {
        "model": None,
        "messages": [{"role": "user", "content": "退款多久到账？"}],
        "stream": True,
        "metadata": {"task": task, "scope": scope, **metadata},
    }


def collect(client: TestClient, body: dict) -> str:
    with client.stream("POST", "/v1/chat/completions", json=body) as response:
        assert response.status_code == 200
        return "".join(response.iter_text())


def parse_events(text: str) -> list[tuple[str, dict]]:
    events: list[tuple[str, dict]] = []
    for block in text.strip().split("\n\n"):
        event = None
        data = None
        for line in block.splitlines():
            if line.startswith("event: "):
                event = line[7:]
            elif line.startswith("data: "):
                data = json.loads(line[6:])
        if event and data is not None:
            events.append((event, data))
    return events


def test_stream_success(ledger, scope):
    client = make_client(ledger, scope)
    text = collect(client, payload(scope))

    assert "event: delta" in text
    events = parse_events(text)
    content = "".join(
        data.get("content", "") for event, data in events if event == "delta"
    )
    assert "[cheap]" in content
    done = [data for event, data in events if event == "done"][0]
    assert done["incomplete"] is False
    assert done["usage_source"] == "provider"
    assert done["cost"] > 0

    balance = ledger.balance(scope)
    assert balance["spent"] > 0
    assert balance["reserved"] == 0


def test_pre_content_failure_falls_back_once(ledger, scope):
    client = make_client(
        ledger,
        scope,
        cheap=FakeProvider("cheap", fail_times=1),
        strong=FakeProvider("strong"),
    )
    text = collect(client, payload(scope))

    assert "event: error" not in text
    events = parse_events(text)
    content = "".join(
        data.get("content", "") for event, data in events if event == "delta"
    )
    assert "[strong]" in content
    done = [data for event, data in events if event == "done"][0]
    assert done["fallback_used"] is True
    assert done["incomplete"] is False
    assert ledger.balance(scope)["reserved"] == 0


def test_mid_stream_failure_does_not_fall_back(ledger, scope):
    client = make_client(
        ledger,
        scope,
        cheap=FakeProvider("cheap", fail_after_chunks=1),
        strong=FakeProvider("strong"),
    )
    text = collect(client, payload(scope))

    assert "[strong]" not in text
    assert "event: error" in text
    events = parse_events(text)
    done = [data for event, data in events if event == "done"][0]
    assert done["incomplete"] is True
    assert ledger.balance(scope)["reserved"] > 0

    trace = client.get(f"/v1/traces/{done['request_id']}").json()
    assert trace["status"] == "provider_error"


def test_missing_done_marks_incomplete(ledger, scope):
    client = make_client(
        ledger,
        scope,
        cheap=FakeProvider("cheap", omit_done=True),
    )
    text = collect(client, payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"][0]
    assert done["incomplete"] is True
    assert done["cost"] == 0
    assert ledger.balance(scope)["reserved"] > 0

    trace = client.get(f"/v1/traces/{done['request_id']}").json()
    assert trace["status"] == "ok_incomplete"


def test_unknown_usage_keeps_reservation(ledger, scope):
    client = make_client(
        ledger,
        scope,
        cheap=FakeProvider("cheap", usage_source="unknown"),
    )
    text = collect(client, payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"][0]
    assert done["incomplete"] is False
    assert done["usage_source"] == "unknown"
    assert done["cost"] == 0
    assert ledger.balance(scope)["reserved"] > 0

    trace = client.get(f"/v1/traces/{done['request_id']}").json()
    assert trace["status"] == "ok_unknown_usage"


def test_streaming_rejects_idempotency_key(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post(
        "/v1/chat/completions",
        json=payload(scope, idempotency_key="stream-key"),
    )
    assert response.status_code == 400


def test_streaming_unknown_scope_returns_404(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post(
        "/v1/chat/completions",
        json=payload(f"{scope}_missing"),
    )
    assert response.status_code == 404


def test_tool_id_name_does_not_commit(ledger, scope):
    tool_only = StreamEvent(
        kind="delta",
        tool_call_delta={
            "tool_calls": [{"id": "call_1", "function": {"name": "lookup"}}]
        },
        visible=False,
    )
    client = make_client(
        ledger,
        scope,
        cheap=SequenceProvider([tool_only], error=ProviderError("boom")),
        strong=FakeProvider("strong"),
    )
    text = collect(client, payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"][0]
    assert done["fallback_used"] is True
    content = "".join(
        data.get("content", "") for event, data in events if event == "delta"
    )
    assert "[strong]" in content


def test_tool_arguments_commit_without_fallback(ledger, scope):
    tool_args = StreamEvent(
        kind="delta",
        tool_call_delta={
            "tool_calls": [
                {
                    "id": "call_1",
                    "function": {"name": "lookup", "arguments": '{"id":1}'},
                }
            ]
        },
        visible=True,
    )
    client = make_client(
        ledger,
        scope,
        cheap=SequenceProvider([tool_args], error=ProviderError("boom")),
        strong=FakeProvider("strong"),
    )
    text = collect(client, payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"][0]
    assert done["fallback_used"] is False
    assert done["incomplete"] is True
    assert "[strong]" not in text


def test_unexpected_adapter_error_emits_one_terminal_pair(ledger, scope):
    delta = StreamEvent(kind="delta", content="partial", visible=True)
    client = make_client(
        ledger,
        scope,
        cheap=SequenceProvider([delta], error=ValueError("bad adapter")),
    )
    text = collect(client, payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"]
    assert len(done) == 1
    assert done[0]["incomplete"] is True
    assert any(
        event == "error" and data["code"] == "internal_error"
        for event, data in events
    )


class SlowReserveLedger:
    def __init__(self, ledger: Ledger, delay: float = 0.2) -> None:
        self._ledger = ledger
        self.delay = delay
        self.reserve_started = threading.Event()

    def reserve(self, **kwargs):
        if kwargs.get("attempt_no") == 2:
            self.reserve_started.set()
            time.sleep(self.delay)
        return self._ledger.reserve(**kwargs)

    def __getattr__(self, name):
        return getattr(self._ledger, name)


@pytest.mark.asyncio
async def test_cancel_during_fallback_reserve_marks_unknown(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    slow = SlowReserveLedger(ledger)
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
    with suppress(asyncio.CancelledError):
        await task

    assert chat.cleanup_task is not None
    await asyncio.wait_for(chat.cleanup_task, timeout=2)

    attempts = [
        attempt for attempt in ledger.recover_open_attempts() if attempt.scope == scope
    ]
    assert all(attempt.status != "RESERVED" for attempt in attempts)
    assert any(attempt.status == "UNKNOWN" for attempt in attempts)
