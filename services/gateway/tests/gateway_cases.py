from __future__ import annotations

import json

from fastapi.testclient import TestClient

from app.ledger import Ledger
from app.ledger.money import to_micros
from app.main import create_app
from app.providers import FakeProvider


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


def payload(scope: str, task: str = "faq_answer", *, stream: bool = False, **metadata):
    return {
        "model": None,
        "messages": [{"role": "user", "content": "退款多久到账？"}],
        "stream": stream,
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


def stream_payload(scope: str, task: str = "faq_answer", **metadata) -> dict:
    return payload(scope, task, stream=True, **metadata)


def attempt_state(ledger, scope):
    with ledger.pool.connection() as conn:
        return conn.execute(
            "SELECT a.request_id, a.status, k.status AS key_state, t.status AS trace "
            "FROM attempts a LEFT JOIN idempotency_keys k USING(scope,request_id) "
            "LEFT JOIN request_traces t USING(request_id) WHERE a.scope=%s",
            (scope,),
        ).fetchall()
