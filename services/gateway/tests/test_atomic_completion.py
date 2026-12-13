"""GW-6: interrupt the actual SQL transaction, then retry via the public endpoint."""

import os
import subprocess
import sys
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Barrier
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient

from app.ledger import AttemptStateError, Ledger, idempotency
from app.main import create_app
from app.providers import FakeProvider

CHAT = "/v1/chat/completions"


@pytest.fixture
def case(ledger, scope):
    ledger.ensure_budget(scope, 1000000, "CNY")
    provider = FakeProvider()
    app = create_app(ledger=ledger, providers={"cheap": provider, "strong": provider})
    body = {
        "messages": [{"role": "user", "content": "hello"}],
        "metadata": {"scope": scope, "session_id": scope, "idempotency_key": "one"},
    }
    yield TestClient(app, raise_server_exceptions=False), provider, body
    with ledger.pool.connection() as conn:
        conn.execute("DELETE FROM request_traces WHERE session_id=%s", (scope,))
        for table in ("idempotency_keys", "attempts", "budgets"):
            conn.execute(f"DELETE FROM {table} WHERE scope=%s", (scope,))


def state(ledger, scope):
    with ledger.pool.connection() as conn:
        return conn.execute(
            "SELECT a.request_id, a.status, k.status AS key_state, t.status AS trace "
            "FROM attempts a LEFT JOIN idempotency_keys k USING(scope,request_id) "
            "LEFT JOIN request_traces t USING(request_id) WHERE a.scope=%s",
            (scope,),
        ).fetchall()


@pytest.mark.parametrize("unknown", [False, True])
def test_snapshot_fault_rolls_back_trace_and_settlement(ledger, scope, case, unknown):
    client, provider, body = case
    if unknown:
        provider.usage_source = "unknown"
    owner = Ledger(ledger.database_url)
    interrupted = TestClient(create_app(owner, {"cheap": provider}), raise_server_exceptions=False)
    complete = owner.complete_idempotency

    def fail_after_update(*args, **kwargs):
        complete(*args, **kwargs)
        raise RuntimeError("crash before commit")

    with closing(owner), patch.object(owner, "complete_idempotency", side_effect=fail_after_update):
        assert interrupted.post(CHAT, json=body).status_code == 500
    (row,) = state(ledger, scope)
    assert row["status"] == "RESERVED" and row["trace"] is None
    assert row["key_state"] == "in_progress"
    assert ledger.balance(scope)["spent"] == 0 < ledger.balance(scope)["reserved"] <= 1
    with TestClient(create_app(ledger, {"cheap": provider})) as restarted:
        response = restarted.post(CHAT, json=body)
        assert response.status_code == 409
        assert response.headers["X-Request-ID"] == row["request_id"]
        assert response.json()["detail"] == "reconciliation_required"
    before = ledger.balance(scope)
    with TestClient(create_app(ledger, {"cheap": provider})) as again:
        assert again.post(CHAT, json=body).headers["X-Request-ID"] == row["request_id"]
    assert state(ledger, scope)[0]["status"] == "UNKNOWN"
    assert ledger.balance(scope) == before
    ledger.release(request_id=row["request_id"], attempt_no=1)
    assert client.post(CHAT, json=body).status_code == 200


def test_failure_trace_fault_rolls_back_release(ledger, scope, case):
    client, provider, body = case
    provider.fail_times = 1
    with patch.object(ledger, "_insert_trace", side_effect=RuntimeError("crash")):
        assert client.post(CHAT, json=body).status_code == 500
    (row,) = state(ledger, scope)
    assert row["status"] == "RESERVED" and row["key_state"] == "in_progress"
    assert ledger.balance(scope)["reserved"] > 0


def test_reserved_total_uses_exact_micros_across_scopes(ledger, scope):
    other = f"test_{uuid.uuid4().hex}"
    first_request = f"req_{uuid.uuid4().hex}"
    second_request = f"req_{uuid.uuid4().hex}"
    ledger.ensure_budget(scope, 1_000, "CNY")
    ledger.ensure_budget(other, 1_000, "CNY")
    ledger.reserve(scope=scope, request_id=first_request, attempt_no=1,
                   provider="fake", model="fake", amount_micros=37, currency="CNY")
    ledger.reserve(scope=other, request_id=second_request, attempt_no=1,
                   provider="fake", model="fake", amount_micros=51, currency="CNY")

    assert ledger.reserved_total([scope, other]) == 88
    assert ledger.reserved_total([]) == 0
    ledger.release(request_id=first_request, attempt_no=1)
    ledger.release(request_id=second_request, attempt_no=1)


def test_one_key_one_reservation_under_contention(ledger, scope, case):
    client, provider, body = case
    barrier = Barrier(2)

    def post(_):
        barrier.wait(timeout=5)
        return client.post(CHAT, json=body).status_code

    with ThreadPoolExecutor(2) as pool:
        codes = sorted(pool.map(post, range(2)))
    assert codes in ([200, 200], [200, 409])
    (row,) = state(ledger, scope)
    assert row["status"] == "SETTLED" and row["key_state"] == "completed"
    assert 0 < ledger.balance(scope)["spent"] <= 1
    assert ledger.balance(scope)["reserved"] == 0
    with pytest.raises(AttemptStateError):
        ledger.restore_response(
            scope=scope,
            idempotency_key="one",
            request_id=row["request_id"],
            response_json=client.post(CHAT, json=body).json(),
        )
    assert client.post(CHAT, json=body).json()["id"] == row["request_id"]


def test_unknown_completed_key_survives_restart_and_late_settlement(ledger, scope, case):
    client, provider, body = case
    provider.usage_source = "unknown"
    original = client.post(CHAT, json=body).json()
    with TestClient(create_app(ledger, {"cheap": provider})) as restarted:
        assert restarted.post(CHAT, json=body).json() == original
    (row,) = state(ledger, scope)
    assert (row["status"], row["key_state"], row["trace"]) == (
        "UNKNOWN",
        "completed",
        "ok_unknown_usage",
    )
    ledger.settle(
        request_id=row["request_id"], attempt_no=1, actual_micros=3, usage_source="reconciled"
    )
    assert client.post(CHAT, json=body).json() == original
    assert ledger.balance(scope)["spent"] == 0.000003


def test_recover_legacy_claims_without_rebilling(ledger, scope, case):
    client, provider, body = case
    original = client.post(CHAT, json=body).json()
    before = ledger.balance(scope)
    with ledger.pool.connection() as conn:
        conn.execute(
            "UPDATE idempotency_keys SET status='in_progress', response_json=NULL WHERE scope=%s",
            (scope,),
        )
        assert idempotency.claim(conn, scope, "unused", scope) is None
    with TestClient(create_app(ledger, {"cheap": provider})) as restarted:
        assert restarted.post(CHAT, json=body).json()["detail"] == "reconciliation_required"
        with ledger.pool.connection() as conn:
            assert idempotency.claim(conn, scope, "unused", scope) is None
    with pytest.raises(AttemptStateError):
        ledger.restore_response(
            scope=scope, idempotency_key="one", request_id="other", response_json=original
        )
    ledger.restore_response(
        scope=scope, idempotency_key="one", request_id=original["id"], response_json=original
    )
    assert client.post(CHAT, json=body).json() == original
    assert ledger.balance(scope) == before


def test_rejection_leaves_no_key_and_late_cleanup_cannot_revive_release(ledger, scope, case):
    client, provider, body = case
    with ledger.pool.connection() as conn:
        conn.execute("UPDATE budgets SET limit_micros=1 WHERE scope=%s", (scope,))
    assert client.post(CHAT, json=body).status_code == 402
    assert state(ledger, scope) == []
    with ledger.pool.connection() as conn:
        assert not conn.execute(
            "SELECT 1 FROM idempotency_keys WHERE scope=%s", (scope,)
        ).fetchone()
        conn.execute("UPDATE budgets SET limit_micros=1000000 WHERE scope=%s", (scope,))
    provider.fail_times = 1
    assert client.post(CHAT, json=body).status_code == 502
    (row,) = state(ledger, scope)
    late = ledger.mark_unknown(request_id=row["request_id"], attempt_no=1)
    assert late.status == "RELEASED"
    assert ledger.balance(scope)["reserved"] == 0


def test_recovery_does_not_drop_late_unknown_trace(ledger, scope, case):
    # A second gateway can observe an in-flight reservation during startup.
    client, provider, body = case
    del body["metadata"]["idempotency_key"]
    provider.usage_source = "unknown"
    mark = ledger.mark_unknown

    def recover_first(**kwargs):
        mark(request_id=kwargs["request_id"], attempt_no=1)
        return mark(**kwargs)

    with patch.object(ledger, "mark_unknown", side_effect=recover_first):
        response = client.post(CHAT, json=body)
    assert response.status_code == 200
    (row,) = state(ledger, scope)
    assert (row["status"], row["trace"]) == ("UNKNOWN", "ok_unknown_usage")
    assert ledger.balance(scope)["reserved"] > 0
    mark(
        request_id=row["request_id"], attempt_no=1, trace={"status": "cancelled", "currency": "CNY"}
    )
    assert state(ledger, scope)[0]["trace"] == "ok_unknown_usage"


def test_replaced_claim_cannot_be_completed_or_deleted(ledger, scope, case):
    client, provider, body = case
    original = provider.chat

    async def replaced(*args, **kwargs):
        with ledger.pool.connection() as conn:
            conn.execute(
                "UPDATE idempotency_keys SET request_id=%s WHERE scope=%s",
                (scope, scope),
            )
        return await original(*args, **kwargs)

    with patch.object(provider, "chat", side_effect=replaced):
        assert client.post(CHAT, json=body).status_code == 500
    (row,) = state(ledger, scope)
    assert row["status"] == "RESERVED" and row["trace"] is None
    with pytest.raises(AttemptStateError):
        ledger.release(request_id=row["request_id"], attempt_no=1, idempotency_key="one")
    assert client.post(CHAT, json=body).status_code == 409
    assert ledger.balance(scope)["spent"] == 0 < ledger.balance(scope)["reserved"] <= 1


@pytest.mark.parametrize("stream", [False, True])
def test_starting_peer_preserves_active_reservation(ledger, scope, case, stream):
    """Roadmap 1: startup between reserve and receipt of usage must skip live owners."""
    client, provider, body = case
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
                assert [r["status"] for r in state(ledger, scope)].count("RESERVED") == 1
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
        assert sorted(r["status"] for r in state(ledger, scope)) == (
            ["RELEASED", "SETTLED"] if stream else ["SETTLED"]
        )
        after = ledger.balance(scope)
        assert after["reserved"] == 0 < after["spent"] <= after["limit"]


def test_dead_owner_recovered_once_under_concurrent_startup(ledger, scope, case):
    """GW-6: preserve money and claim until a verified bill arrives."""
    _, provider, body = case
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
    assert state(ledger, scope)[0]["status"] == "RESERVED"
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


def test_lost_owner_session_blocks_new_calls_and_keeps_completed_replay(ledger, scope, case):
    """A disconnected owner may read a snapshot but must not create unprotected work."""
    client, provider, body = case
    initial = client.post(CHAT, json=body).json()
    balance = ledger.balance(scope)
    ledger._owner.close()
    with patch.object(provider, "chat") as chat:
        assert client.post(CHAT, json=body).json() == initial
        body["metadata"]["idempotency_key"] = "second"
        assert client.post(CHAT, json=body).status_code == 500
        chat.assert_not_called()
    assert ledger.balance(scope) == balance
    assert len(state(ledger, scope)) == 1
    with ledger.pool.connection() as conn:
        assert not conn.execute(
            "SELECT 1 FROM idempotency_keys WHERE scope=%s AND idempotency_key='second'", (scope,)
        ).fetchone()
