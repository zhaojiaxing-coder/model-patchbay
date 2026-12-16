"""Contract checks for the isolated Go evaluation deployment."""
import os
from uuid import uuid4

import httpx
import pytest

from eval import remote
from eval.catalog import DATA
from eval.identity import digest
from eval.policy import RulePolicy
from eval.run import load_conversations
from eval.runner import EvalRunner


def test_eval_token_required(monkeypatch):
    monkeypatch.delenv("GATEWAY_EVAL_TOKEN", raising=False)
    with pytest.raises(ValueError, match="GATEWAY_EVAL_TOKEN"):
        remote.headers()


@pytest.mark.skipif(os.getenv("TEST_GO_EVAL") != "1", reason="isolated Go gateway required")
@pytest.mark.asyncio
async def test_remote_resume_and_budget():
    runtime = remote.runtime()
    assert remote.provider_mode(runtime) == "fake"
    samples = load_conversations(DATA["seed"], "dev")[:1]
    run = uuid4().hex
    scopes = ["eval_" + digest("gateway", run, samples[0].conversation_id)]
    runner = EvalRunner(runtime=runtime, policy=RulePolicy(), run_id=run, profile="all_strong")
    first = await runner.run(samples)
    assert all(t.tier == "strong" and t.trace_status == "ok" for t in first[0].turns)
    before = await remote.totals(runtime, scopes)
    assert before["attempts"] == len(samples[0].user_turns)
    assert before["reserved"] == before["unknown"] == 0
    assert first == await runner.run(samples)
    assert await remote.totals(runtime, scopes) == before
    with pytest.raises(ValueError, match="evaluation input changed"):
        await EvalRunner(runtime=runtime, policy=RulePolicy(), run_id=run).run(samples)
    with pytest.raises(httpx.HTTPStatusError):
        await remote.totals(dict(runtime, revision="stale"), scopes)
