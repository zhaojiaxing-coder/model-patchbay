"""Compare two dedicated, fake-only gateways, each with its own empty ledger."""

import json
import os
from uuid import uuid4

import httpx
import pytest

pytestmark = pytest.mark.skipif(
    os.getenv("TEST_GATEWAY_PARITY") != "1", reason="requires dedicated fake-only instances"
)


def stable(data):
    if isinstance(data, (list, tuple)):
        return [stable(row) for row in data]
    if isinstance(data, dict):
        volatile = {"id", "request_id", "created", "created_at", "updated_at", "latency_ms"}
        return {key: stable(value) for key, value in data.items() if key not in volatile}
    return data


def observe(client, task, stream, text, key):
    meta = {"task": task, "session_id": key, "force_tier": "strong"}
    if not stream:
        meta["idempotency_key"] = key
    payload = {
        "messages": [{"role": "user", "content": text}],
        "metadata": meta,
        "stream": stream,
    }
    path = "/v1/chat/completions"
    response = client.post(path, json=payload)
    if response.status_code == 422:
        assert response.json() == {"detail": "guardrail_payment_card"}
        request_id = response.headers["x-request-id"]
        data = response.json()
    elif stream:
        response.raise_for_status()
        data = [
            (event, json.loads(body.removeprefix("data: ")))
            for event, body in (f.splitlines() for f in response.text.strip().split("\n\n"))
        ]
        assert data[-1][0] == "event: done" and not data[-1][1]["incomplete"]
        request_id = data[-1][1]["request_id"]
    else:
        data = response.raise_for_status().json()
        assert client.post(path, json=payload).json() == data
        request_id = data["id"]
    trace = client.get("/v1/traces/" + request_id).raise_for_status().json()
    assert trace["request_id"] == request_id
    balance = client.get("/v1/balance").raise_for_status().json()
    assert balance["reserved"] == 0 and balance["spent"] <= balance["limit"]
    return stable([data, trace, balance])


@pytest.mark.parametrize("stream", [False, True])
@pytest.mark.parametrize(
    "task,text",
    [
        ("faq_answer", "退款多久到账？"),
        ("ticket_extract", "请建单"),
        ("intent", "4111111111111111"),
    ],
)
def test_http_parity(stream, task, text):
    key = uuid4().hex
    with (
        httpx.Client(base_url=os.environ["REFERENCE_URL"], trust_env=False) as old,
        httpx.Client(base_url=os.environ["GO_URL"], trust_env=False) as new,
    ):
        assert observe(old, task, stream, text, key) == observe(new, task, stream, text, key)
