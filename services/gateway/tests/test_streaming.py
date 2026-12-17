from __future__ import annotations

from gateway_cases import collect, make_client, parse_events, stream_payload

from app.providers import FakeProvider, ProviderError, StreamEvent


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


def test_stream_success(ledger, scope):
    client = make_client(ledger, scope)
    text = collect(client, stream_payload(scope))

    assert "event: delta" in text
    events = parse_events(text)
    content = "".join(data.get("content", "") for event, data in events if event == "delta")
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
    text = collect(client, stream_payload(scope))

    assert "event: error" not in text
    events = parse_events(text)
    content = "".join(data.get("content", "") for event, data in events if event == "delta")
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
    text = collect(client, stream_payload(scope))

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
    text = collect(client, stream_payload(scope))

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
    text = collect(client, stream_payload(scope))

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
        json=stream_payload(scope, idempotency_key="stream-key"),
    )
    assert response.status_code == 400


def test_streaming_unknown_scope_returns_404(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post(
        "/v1/chat/completions",
        json=stream_payload(f"{scope}_missing"),
    )
    assert response.status_code == 404


def test_tool_id_name_does_not_commit(ledger, scope):
    tool_only = StreamEvent(
        kind="delta",
        tool_call_delta={"tool_calls": [{"id": "call_1", "function": {"name": "lookup"}}]},
        visible=False,
    )
    client = make_client(
        ledger,
        scope,
        cheap=SequenceProvider([tool_only], error=ProviderError("boom")),
        strong=FakeProvider("strong"),
    )
    text = collect(client, stream_payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"][0]
    assert done["fallback_used"] is True
    content = "".join(data.get("content", "") for event, data in events if event == "delta")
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
    text = collect(client, stream_payload(scope))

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
    text = collect(client, stream_payload(scope))

    events = parse_events(text)
    done = [data for event, data in events if event == "done"]
    assert len(done) == 1
    assert done[0]["incomplete"] is True
    assert any(event == "error" and data["code"] == "internal_error" for event, data in events)
