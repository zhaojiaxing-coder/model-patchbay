"""GW-6: interrupt the actual SQL transaction, then retry via the public endpoint."""

import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Barrier
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient
from gateway_cases import attempt_state

from app.ledger import Ledger
from app.main import create_app
from app.providers import FakeProvider

CHAT = "/v1/chat/completions"


@pytest.mark.parametrize("stream", [False, True])
def test_starting_peer_preserves_active_reservation(ledger, scope, idempotent_chat, stream):
    """Roadmap 1: startup between reserve and receipt of usage must skip live owners."""
    client, provider, body = idempotent_chat
    entered, resume = Barrier(2), Barrier(2)
    calls = []

    def pause():
        calls.append(1)
        entered.wait(timeout=10)
        resume.wait(timeout=10)

    async def chat(*args, **kwargs):
        pause()
        return await FakeProvider().chat(*args, **kwargs)

    async def events(*args, **kwargs):
        pause()
        async for event in FakeProvider().stream(*args, **kwargs):
            yield event

    if stream:
        body["stream"] = True
        del body["metadata"]["idempotency_key"]
        provider.fail_times = 1
        client.app.state.providers["strong"] = FakeProvider()
        client.app.state.providers["strong"].stream = events
    else:
        provider.chat = chat
    with client, ThreadPoolExecutor(1) as pool, closing(Ledger(ledger.database_url)) as other:
        future = pool.submit(client.post, CHAT, json=body)
        entered.wait(timeout=10)
        before = ledger.balance(scope)
        with TestClient(create_app(other, {"cheap": FakeProvider()})) as peer:
            try:
                assert [r["status"] for r in attempt_state(ledger, scope)].count("RESERVED") == 1
                assert before == other.balance(scope)
                assert before["spent"] == 0 < before["reserved"] <= before["limit"]
                if not stream:
                    duplicate = peer.post(CHAT, json=body)
                    assert duplicate.status_code == 409
                    assert duplicate.json()["detail"] == "duplicate request in progress"
            finally:
                resume.wait(timeout=10)
            response = future.result(timeout=10)
            assert response.status_code == 200
            if not stream:
                assert peer.post(CHAT, json=body).json() == response.json()
        assert calls == [1]
        assert sorted(r["status"] for r in attempt_state(ledger, scope)) == (
            ["RELEASED", "SETTLED"] if stream else ["SETTLED"]
        )
        after = ledger.balance(scope)
        assert after["reserved"] == 0 < after["spent"] <= after["limit"]


def test_dead_owner_recovered_once_under_concurrent_startup(ledger, scope, idempotent_chat):
    """GW-6: preserve money and claim until a verified bill arrives."""
    _, provider, body = idempotent_chat
    # Exit without finally/close, after the actual reservation transaction commits.
    crash = subprocess.run(
        [
            sys.executable,
            "-c",
            """
import os
from app.ledger import Ledger
owner = Ledger(os.environ["GATEWAY_TEST_DATABASE_URL"])
scope = os.environ["TEST_SCOPE"]
owner.reserve(scope=scope, request_id=scope, attempt_no=1, provider="cheap",
              model="fake", amount_micros=100, currency="CNY", idempotency_key="one")
os._exit(42)
""",
        ],
        env={**os.environ, "GATEWAY_TEST_DATABASE_URL": ledger.database_url, "TEST_SCOPE": scope},
        timeout=15,
    )
    assert crash.returncode == 42
    assert attempt_state(ledger, scope)[0]["status"] == "RESERVED"
    gate = Barrier(2)

    def restart(_):
        with closing(Ledger(ledger.database_url)) as peer:
            gate.wait(timeout=10)
            with TestClient(create_app(peer, {"cheap": provider})) as client:
                response = client.post(CHAT, json=body)
                assert response.status_code == 409
                assert response.headers["X-Request-ID"] == scope
                assert response.json()["detail"] == "reconciliation_required"

    with ThreadPoolExecutor(2) as pool, patch.object(provider, "chat") as chat:
        list(pool.map(restart, range(2)))
        chat.assert_not_called()
    assert ledger.balance(scope)["reserved"] == 0.0001
    assert ledger.balance(scope)["spent"] == 0
    for _ in range(2):
        ledger.settle(request_id=scope, attempt_no=1, actual_micros=70, usage_source="reconciled")
    balance = ledger.balance(scope)
    assert balance["reserved"] == 0 < balance["spent"] == 0.00007 <= balance["limit"]


def test_lost_owner_session_blocks_new_calls_and_keeps_completed_replay(
    ledger, scope, idempotent_chat
):
    """A disconnected owner may read a snapshot but must not create unprotected work."""
    client, provider, body = idempotent_chat
    initial = client.post(CHAT, json=body).json()
    balance = ledger.balance(scope)
    ledger._session.owner.close()
    with patch.object(provider, "chat") as chat:
        assert client.post(CHAT, json=body).json() == initial
        body["metadata"]["idempotency_key"] = "second"
        assert client.post(CHAT, json=body).status_code == 500
        chat.assert_not_called()
    assert ledger.balance(scope) == balance
    assert len(attempt_state(ledger, scope)) == 1
    with ledger.pool.connection() as conn:
        assert not conn.execute(
            "SELECT 1 FROM idempotency_keys WHERE scope=%s AND idempotency_key='second'", (scope,)
        ).fetchone()
