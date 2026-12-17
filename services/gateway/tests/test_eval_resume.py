from __future__ import annotations

import pytest
from evaluation_cases import RecordingProvider, load_seed

from app.main import create_app
from app.providers import FakeProvider
from eval.policy import RulePolicy
from eval.runner import EvalRunner


async def test_resume_after_lost_reply_reuses_budget_history_and_turns(ledger, scope):
    """Roadmap 1: a client crash after commit cannot create another paid request."""
    from unittest.mock import patch

    import httpx

    sample = next(c for c in load_seed() if len(c.user_turns) >= 2)
    provider = RecordingProvider()
    app = create_app(ledger, {"cheap": provider, "strong": provider}, eval_mode=True)

    def runner(run_id, profile="rule"):
        return EvalRunner(
            app=app, ledger=ledger, policy=RulePolicy(), run_id=run_id, profile=profile
        )

    post = httpx.AsyncClient.post
    seen = []

    async def lost(client, path, **kwargs):
        response = await post(client, path, **kwargs)
        seen.append((kwargs["json"]["metadata"], response.json()["id"]))
        raise httpx.ReadTimeout("reply lost after commit")

    sessions = set()
    try:
        with patch.object(httpx.AsyncClient, "post", lost), pytest.raises(httpx.ReadTimeout):
            await runner(scope).run([sample])
        meta, request_id = seen[0]
        sessions.add(meta["scope"])
        (resumed,) = await runner(scope).run([sample])
        first = resumed.turns[0]
        assert (first.request_id, first.session_id, first.idempotency_key) == (
            request_id,
            meta["scope"],
            meta["idempotency_key"],
        )
        assert provider.calls[1][1]["content"] == first.response
        balance = ledger.balance(first.session_id)
        assert balance["reserved"] == 0 < balance["spent"] <= balance["limit"]
        assert await runner(scope).run([sample]) == [resumed]
        assert ledger.balance(first.session_id) == balance
        assert len(provider.calls) == len(sample.user_turns)
        with pytest.raises(ValueError, match="input"):
            await runner(scope, "all_strong").run([sample])
        changed = sample.model_copy(deep=True)
        changed.user_turns[0].text = "another input"
        with pytest.raises(ValueError, match="input"):
            await runner(scope).run([changed])
        assert len(provider.calls) == len(sample.user_turns)
        (fresh,) = await runner(scope + "_new").run([sample])
        sessions.add(fresh.turns[0].session_id)
        assert len(sessions) == 2
        assert fresh.turns[0].idempotency_key != first.idempotency_key
        assert len(provider.calls) == 2 * len(sample.user_turns)
    finally:
        with ledger.pool.connection() as conn:
            for sid in sessions:
                conn.execute("DELETE FROM request_traces WHERE session_id=%s", (sid,))
                for table in ("idempotency_keys", "attempts", "budgets"):
                    conn.execute(f"DELETE FROM {table} WHERE scope=%s", (sid,))


async def test_error_stops_dependent_turns_until_resume(ledger, scope):
    """A later snapshot must never capture synthetic error history."""
    sample = next(c for c in load_seed() if len(c.user_turns) >= 2)
    provider = FakeProvider(fail_times=1)
    app = create_app(ledger, {"cheap": provider, "strong": provider}, eval_mode=True)
    runner = EvalRunner(app=app, ledger=ledger, policy=RulePolicy())
    (result,) = await runner.run([sample])
    sid = result.turns[0].session_id
    try:
        assert len(result.turns) == 1 and result.turns[0].error
        assert ledger.balance(sid)["spent"] == ledger.balance(sid)["reserved"] == 0
        (retry,) = await runner.run([sample])
        assert len(retry.turns) == len(sample.user_turns)
        assert all(not t.error and t.session_id == sid for t in retry.turns)
    finally:
        with ledger.pool.connection() as conn:
            conn.execute("DELETE FROM request_traces WHERE session_id=%s", (sid,))
            for table in ("idempotency_keys", "attempts", "budgets"):
                conn.execute(f"DELETE FROM {table} WHERE scope=%s", (sid,))


@pytest.mark.parametrize("duplicate", ["conversation", "turn"])
async def test_duplicate_eval_ids_rejected_before_first_call(ledger, duplicate):
    sample = load_seed()[0]
    provider = RecordingProvider()
    app = create_app(ledger, {"cheap": provider}, eval_mode=True)
    runner = EvalRunner(app=app, ledger=ledger, policy=RulePolicy())
    if duplicate == "turn":
        sample.turns.append(sample.user_turns[0])
    with pytest.raises(ValueError, match="duplicate"):
        await runner.run([sample] if duplicate == "turn" else [sample, sample])
    assert not provider.calls
