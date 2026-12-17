from __future__ import annotations

from contextlib import closing

from fastapi.testclient import TestClient
from gateway_cases import make_client, payload

from app.ledger import Ledger
from app.ledger.money import to_micros
from app.main import create_app
from app.providers import FakeProvider, ProviderResult


class CaptureProvider:
    name = "capture"

    def __init__(self, usage_source: str = "provider") -> None:
        self.kwargs: dict | None = None
        self.usage_source = usage_source

    async def chat(self, messages, model, **kwargs):
        self.kwargs = kwargs
        return ProviderResult(
            content="captured",
            model=model,
            prompt_tokens=10,
            completion_tokens=5,
            usage_source=self.usage_source,
        )


def test_chat_success_and_cost(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post("/v1/chat/completions", json=payload(scope))
    assert response.status_code == 200
    body = response.json()
    assert body["metadata"]["provider"] == "cheap"
    assert body["metadata"]["cost"] > 0
    assert body["choices"][0]["message"]["content"].startswith("[cheap]")

    balance = ledger.balance(scope)
    assert balance["spent"] > 0
    assert balance["reserved"] == 0


def test_ticket_extract_routes_strong(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post("/v1/chat/completions", json=payload(scope, task="ticket_extract"))
    assert response.status_code == 200
    assert response.json()["metadata"]["provider"] == "strong"


def test_budget_rejection(ledger, scope):
    tiny_scope = f"{scope}_tiny"
    ledger.ensure_budget(tiny_scope, to_micros("0.000001"), "CNY")
    client = make_client(ledger, scope)
    response = client.post("/v1/chat/completions", json=payload(tiny_scope))
    assert response.status_code == 402


def test_provider_error_releases_reservation(ledger, scope):
    client = make_client(ledger, scope, cheap=FakeProvider("cheap", fail_times=1))
    response = client.post("/v1/chat/completions", json=payload(scope))
    assert response.status_code == 502
    balance = ledger.balance(scope)
    assert balance["reserved"] == 0
    assert balance["spent"] == 0


def test_streaming_is_supported_in_m2(ledger, scope):
    client = make_client(ledger, scope)
    body = payload(scope)
    body["stream"] = True
    response = client.post("/v1/chat/completions", json=body)
    assert response.status_code == 200
    assert "event: done" in response.text
    assert b"gateway_first_token_latency_seconds_count" in client.get("/metrics").content


def test_trace_endpoint(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post("/v1/chat/completions", json=payload(scope))
    request_id = response.json()["metadata"]["request_id"]

    trace = client.get(f"/v1/traces/{request_id}")
    assert trace.status_code == 200
    data = trace.json()
    assert data["request_id"] == request_id
    assert data["status"] == "ok"
    assert data["total_cost"] > 0


def test_max_tokens_is_passed_to_provider(ledger, scope):
    provider = CaptureProvider()
    client = make_client(ledger, scope, cheap=provider)
    response = client.post(
        "/v1/chat/completions",
        json=payload(scope, max_output_tokens=64),
    )
    assert response.status_code == 200
    assert provider.kwargs is not None
    assert provider.kwargs["max_tokens"] == 64


def test_unknown_usage_keeps_reservation(ledger, scope):
    provider = CaptureProvider(usage_source="unknown")
    client = make_client(ledger, scope, cheap=provider)
    response = client.post("/v1/chat/completions", json=payload(scope))
    assert response.status_code == 200
    body = response.json()
    assert body["metadata"]["usage_source"] == "unknown"
    assert body["metadata"]["cost"] == 0
    assert ledger.balance(scope)["reserved"] > 0
    trace = client.get(f"/v1/traces/{body['metadata']['request_id']}").json()
    assert trace["status"] == "ok_unknown_usage"


def test_idempotency_key_replays_response(ledger, scope):
    client = make_client(ledger, scope)
    first = client.post(
        "/v1/chat/completions",
        json=payload(scope, idempotency_key="key-1"),
    )
    assert first.status_code == 200
    spent_after_first = ledger.balance(scope)["spent"]

    second = client.post(
        "/v1/chat/completions",
        json=payload(scope, idempotency_key="key-1"),
    )
    assert second.status_code == 200
    assert second.json()["metadata"]["request_id"] == first.json()["metadata"]["request_id"]
    assert ledger.balance(scope)["spent"] == spent_after_first


def test_unknown_scope_returns_404(ledger, scope):
    client = make_client(ledger, scope)
    response = client.post(
        "/v1/chat/completions",
        json=payload(f"{scope}_missing"),
    )
    assert response.status_code == 404


def test_startup_recovery_marks_reserved_unknown(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    with closing(Ledger(ledger.database_url)) as owner:
        owner.reserve(
            scope=scope,
            request_id=f"{scope}:recover",
            attempt_no=1,
            provider="cheap",
            model="fake-cheap",
            amount_micros=to_micros("0.10"),
            currency="CNY",
        )

    app = create_app(
        ledger=ledger,
        providers={"cheap": FakeProvider("cheap"), "strong": FakeProvider("strong")},
    )
    with TestClient(app):
        pass

    recovered = [attempt for attempt in ledger.recover_open_attempts() if attempt.scope == scope]
    assert len(recovered) == 1
    assert recovered[0].status == "UNKNOWN"
    with ledger.pool.connection() as conn:
        conn.execute("DELETE FROM attempts WHERE scope=%s", (scope,))
        conn.execute("DELETE FROM budgets WHERE scope=%s", (scope,))


def test_failed_attempt_releases_key_and_allows_exactly_one_charged_retry(ledger, scope):
    """GW-6: provider failure releases both claims, then a completed retry replays."""
    client = make_client(ledger, scope, cheap=FakeProvider("cheap", fail_times=1))
    body = payload(scope, session_id=scope, idempotency_key="retry")
    try:
        failed = client.post("/v1/chat/completions", json=body)
        assert failed.status_code == 502
        assert ledger.balance(scope)["reserved"] == ledger.balance(scope)["spent"] == 0
        success = client.post("/v1/chat/completions", json=body)
        assert success.status_code == 200
        assert client.post("/v1/chat/completions", json=body).json() == success.json()
        with ledger.pool.connection() as conn:
            states = conn.execute(
                "SELECT a.status, t.status AS trace FROM attempts a "
                "JOIN request_traces t USING (request_id) WHERE a.scope = %s ORDER BY a.status",
                (scope,),
            ).fetchall()
        assert states == [
            {"status": "RELEASED", "trace": "provider_error"},
            {"status": "SETTLED", "trace": "ok"},
        ]
        balance = ledger.balance(scope)
        assert balance["reserved"] == 0
        assert 0 < balance["spent"] == success.json()["metadata"]["cost"] <= balance["limit"]
    finally:
        with ledger.pool.connection() as conn:
            conn.execute("DELETE FROM request_traces WHERE session_id = %s", (scope,))
            conn.execute("DELETE FROM idempotency_keys WHERE scope = %s", (scope,))
            conn.execute("DELETE FROM attempts WHERE scope = %s", (scope,))
            conn.execute("DELETE FROM budgets WHERE scope = %s", (scope,))


def test_prometheus_metrics_use_bounded_route_labels(ledger, scope):
    client = make_client(ledger, scope)
    assert client.post("/v1/chat/completions", json=payload(scope)).status_code == 200

    metrics = client.get("/metrics")

    assert metrics.status_code == 200
    assert b'gateway_http_requests_total{route="chat_completions",status="200"}' in metrics.content
    assert scope.encode() not in metrics.content
