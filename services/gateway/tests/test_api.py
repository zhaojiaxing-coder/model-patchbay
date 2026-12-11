from __future__ import annotations

from fastapi.testclient import TestClient

from app.ledger import Ledger
from app.main import create_app
from app.money import to_micros
from app.providers import FakeProvider


def make_client(ledger: Ledger, scope: str, *, cheap=None, strong=None) -> TestClient:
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
        "stream": False,
        "metadata": {"task": task, "scope": scope, **metadata},
    }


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
    response = client.post(
        "/v1/chat/completions", json=payload(scope, task="ticket_extract")
    )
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


def test_streaming_is_rejected_in_m1(ledger, scope):
    client = make_client(ledger, scope)
    body = payload(scope)
    body["stream"] = True
    response = client.post("/v1/chat/completions", json=body)
    assert response.status_code == 400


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
