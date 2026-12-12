from collections.abc import Iterator
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient
from psycopg import OperationalError

from app.ledger import Ledger
from app.main import create_app
from app.money import to_micros
from app.providers import FakeProvider

CHAT = "/v1/chat/completions"


@pytest.fixture
def provider() -> FakeProvider:
    return FakeProvider()


@pytest.fixture
def client(ledger: Ledger, scope: str, provider: FakeProvider) -> Iterator[TestClient]:
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    app = create_app(ledger=ledger, providers={"cheap": provider, "strong": provider})
    try:
        yield TestClient(app)
    finally:
        with ledger.pool.connection() as conn:
            conn.execute("DELETE FROM request_traces WHERE session_id = %s", (scope,))
            conn.execute("DELETE FROM idempotency_keys WHERE scope = %s", (scope,))
            conn.execute("DELETE FROM attempts WHERE scope = %s", (scope,))
            conn.execute("DELETE FROM budgets WHERE scope = %s", (scope,))
            assert conn.execute(
                "SELECT count(*) FROM request_traces WHERE session_id = %s", (scope,)
            ).fetchone()["count"] == 0


@pytest.mark.parametrize("stream", [False, True])
@pytest.mark.parametrize(
    ("role", "parts"),
    [
        *(
            (role, ["4111-1111", "1111\t1111", "hello"])
            for role in ("user", "system", "assistant", "tool")
        ),
        ("user", ["4111111111111111 1"]),
        ("user", ["4111111111111111", "1"]),
        ("user", ["2\u00a04111-1111\t1111\u20111111 1"]),
        ("user", ["4111111111111111 " + "8" * 30]),
        ("user", ["8" * 30 + " 4111111111111111"]),
    ],
)
def test_reject_before_side_effects(
    client: TestClient,
    ledger: Ledger,
    scope: str,
    provider: FakeProvider,
    stream: bool,
    role: str,
    parts: list[str],
) -> None:
    before = ledger.balance(scope)
    metadata = {"scope": scope, "session_id": scope, "prompt_version": "test-v2"}
    if not stream:
        metadata["idempotency_key"] = "retry"
    body = {
        "stream": stream,
        "metadata": metadata,
        "messages": [
            {"role": role, "content": "sensitive " + parts[0]},
            *({"role": "assistant", "content": part} for part in parts[1:]),
        ],
    }
    with (
        patch.object(ledger, "reserve", wraps=ledger.reserve) as reserve,
        patch.object(ledger, "claim_idempotency", wraps=ledger.claim_idempotency) as claim,
        patch.object(provider, "chat", wraps=provider.chat) as chat,
        patch.object(provider, "stream", wraps=provider.stream) as events,
    ):
        response = client.post(CHAT, json=body)
        assert response.status_code == 422
        assert response.json() == {"detail": "guardrail_payment_card"}
        reserve.assert_not_called()
        claim.assert_not_called()
        chat.assert_not_called()
        events.assert_not_called()
    assert ledger.balance(scope) == before
    request_id = response.headers["X-Request-ID"]
    trace = client.get(f"/v1/traces/{request_id}").json()
    assert trace["request_id"] == request_id
    assert trace["session_id"] == scope
    assert trace["prompt_version"] == "test-v2"
    assert trace["status"] == "guardrail_payment_card"
    assert trace["total_cost"] == 0
    assert trace["provider"] is None and trace["model"] is None
    assert trace["route_reason"] == "guardrail_payment_card"
    assert "sensitive" not in str(trace)


def test_blocked_key_can_be_reused_and_replayed(
    client: TestClient, ledger: Ledger, scope: str
) -> None:
    metadata = {"scope": scope, "session_id": scope, "idempotency_key": "reuse"}
    blocked = {"metadata": metadata, "messages": [{"role": "tool", "content": "4111111111111111"}]}
    safe = {"metadata": metadata, "messages": [{"role": "tool", "content": "4111111111111112"}]}
    assert client.post(CHAT, json=blocked).status_code == 422
    first = client.post(CHAT, json=safe)
    assert first.status_code == 200
    after = ledger.balance(scope)
    assert after["spent"] > 0 and after["reserved"] == 0
    assert client.post(CHAT, json=blocked).status_code == 422
    assert client.post(CHAT, json=safe).json() == first.json()
    assert ledger.balance(scope) == after


def test_block_does_not_release_another_requests_claim(
    client: TestClient, ledger: Ledger, scope: str
) -> None:
    claimed, _ = ledger.claim_idempotency(
        scope=scope, idempotency_key="busy", request_id=f"{scope}:owner"
    )
    assert claimed
    metadata = {"scope": scope, "session_id": scope, "idempotency_key": "busy"}
    blocked = {"metadata": metadata, "messages": [{"role": "user", "content": "4111111111111111"}]}
    safe = {"metadata": metadata, "messages": [{"role": "user", "content": "hello"}]}
    assert client.post(CHAT, json=blocked).status_code == 422
    assert client.post(CHAT, json=safe).status_code == 409


def test_unknown_scope_keeps_404_before_guardrail(
    client: TestClient, scope: str
) -> None:
    response = client.post(
        CHAT,
        json={
            "messages": [{"role": "user", "content": "4111111111111111"}],
            "metadata": {"scope": f"{scope}_missing"},
        },
    )
    assert response.status_code == 404
    assert "X-Request-ID" not in response.headers


@pytest.mark.parametrize("stream", [False, True])
def test_guardrail_trace_sanitizes_metadata_nul(
    client: TestClient, scope: str, stream: bool
) -> None:
    response = client.post(
        CHAT,
        json={
            "stream": stream,
            "messages": [{"role": "user", "content": "4111111111111111"}],
            "metadata": {"scope": scope, "session_id": scope, "prompt_version": "bad\u0000value"},
        },
    )
    assert response.status_code == 422
    request_id = response.headers["X-Request-ID"]
    trace = client.get(f"/v1/traces/{request_id}").json()
    assert trace["prompt_version"] == "bad\ufffdvalue"


@pytest.mark.parametrize("stream", [False, True])
def test_guardrail_trace_drops_card_copied_into_metadata(
    client: TestClient, scope: str, stream: bool
) -> None:
    response = client.post(CHAT, json={
        "stream": stream,
        "messages": [{"role": "user", "content": "4111111111111111"}],
        "metadata": {"scope": scope, "session_id": scope,
                     "prompt_version": "private 4111111111111111", "task": "4111111111111111"},
    })
    assert response.status_code == 422
    trace = client.get(f"/v1/traces/{response.headers['X-Request-ID']}").json()
    assert trace["task"] is None
    assert trace["prompt_version"] is None
    assert "4111111111111111" not in str(trace)


@pytest.mark.parametrize("stream", [False, True])
def test_guardrail_still_rejects_when_trace_storage_fails(
    client: TestClient, ledger: Ledger, scope: str, provider: FakeProvider, stream: bool
) -> None:
    before = ledger.balance(scope)
    with (
        patch.object(ledger, "save_trace", side_effect=OperationalError("write failed")),
        patch.object(ledger, "reserve", wraps=ledger.reserve) as reserve,
        patch.object(ledger, "claim_idempotency", wraps=ledger.claim_idempotency) as claim,
        patch.object(provider, "chat", wraps=provider.chat) as chat,
        patch.object(provider, "stream", wraps=provider.stream) as events,
    ):
        result = client.post(CHAT, json={
            "stream": stream,
            "metadata": {"scope": scope, "session_id": scope},
            "messages": [{"role": "user", "content": "4111111111111111"}],
        })
        assert result.status_code == 422
        assert result.json() == {"detail": "guardrail_payment_card"}
        assert "X-Request-ID" not in result.headers
        reserve.assert_not_called()
        claim.assert_not_called()
        chat.assert_not_called()
        events.assert_not_called()
    assert ledger.balance(scope) == before
