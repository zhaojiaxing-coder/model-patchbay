from __future__ import annotations

import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.ledger.money import to_micros
from app.main import create_app
from app.providers import FakeProvider, ProviderResult
from eval.policy import RulePolicy
from eval.runner import ConversationResult, EvalRunner
from eval.schema import Action, Conversation, Turn
from eval.scorer import score

SEED_DIR = Path("eval/datasets/seed")


def load_seed() -> list[Conversation]:
    conversations = []
    for path in sorted(SEED_DIR.glob("*.jsonl")):
        for line in path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                conversations.append(Conversation.model_validate(json.loads(line)))
    return conversations


def test_seed_has_real_and_rewrite_sources():
    conversations = load_seed()
    assert len(conversations) >= 12
    sources = {item.source_type for item in conversations}
    assert "crowd_task" in sources
    assert "faq_rewrite" in sources
    assert all(item.license for item in conversations)
    assert all(item.split in {"dev", "holdout"} for item in conversations)


def test_seed_group_split_is_disjoint():
    conversations = load_seed()
    dev_groups = {item.template_family for item in conversations if item.split == "dev"}
    holdout_groups = {item.template_family for item in conversations if item.split == "holdout"}
    assert dev_groups
    assert holdout_groups
    assert not (dev_groups & holdout_groups)


def test_crosswoz_labels_come_from_dialog_act():
    crosswoz = [item for item in load_seed() if item.source_type == "crowd_task"]
    assert crosswoz
    assert all(item.label_source == "dialog_act" for item in crosswoz)


def test_rule_policy_actions():
    policy = RulePolicy()
    assert policy.decide("我要退款").action == Action.CLARIFY
    assert policy.decide("订单 FS20261212001 申请退款").action == Action.DRAFT_TICKET
    assert policy.decide("转人工").action == Action.HANDOFF
    assert policy.decide("帮我写一首诗").action == Action.REFUSED
    assert policy.decide("会员自动续费怎么关闭？").action == Action.AI_RESOLVED


def test_scorer_reports_ticket_and_handoff_split():
    results = [
        ConversationResult(
            conversation_id="ticket-missed",
            expected_label=Action.DRAFT_TICKET,
            predicted_label=Action.AI_RESOLVED,
        ),
        ConversationResult(
            conversation_id="handoff-false",
            expected_label=Action.AI_RESOLVED,
            predicted_label=Action.HANDOFF,
        ),
    ]
    metrics = score(results)
    assert metrics["ticket_missed"] == 1
    assert metrics["handoff_false"] == 1
    assert metrics["ticket_false"] == 0
    assert metrics["handoff_missed"] == 0


class RecordingProvider:
    name = "recording"

    def __init__(self) -> None:
        self.calls: list[list[dict]] = []

    async def chat(self, messages, model, **kwargs):
        self.calls.append([message.model_dump() for message in messages])
        last = messages[-1].content
        return ProviderResult(
            content=f"[recording] {last}",
            model=model,
            prompt_tokens=10,
            completion_tokens=5,
            usage_source="provider",
        )

    def stream(self, messages, model, **kwargs):
        raise NotImplementedError


@pytest.mark.asyncio
async def test_runner_preserves_multiturn_history(ledger, scope):
    conversation = Conversation(
        conversation_id="multi-turn",
        turns=[
            Turn(turn_id=0, role="user", text="第一问"),
            Turn(turn_id=1, role="assistant", text="第一答"),
            Turn(turn_id=2, role="user", text="第二问"),
        ],
        final_label=Action.AI_RESOLVED,
        source="test",
        license="test",
        language="zh",
        scenario="faq",
        difficulty="multi_turn",
        template_family="test",
        source_type="synthetic_gap",
        split="dev",
    )
    provider = RecordingProvider()
    app = create_app(
        ledger=ledger,
        providers={"cheap": provider, "strong": provider},
        eval_mode=True,
    )
    runner = EvalRunner(
        app=app,
        ledger=ledger,
        policy=RulePolicy(),
        profile="all_cheap",
    )
    await runner.run([conversation])

    assert len(provider.calls) == 2
    second_call = provider.calls[1]
    assert [message["content"] for message in second_call] == [
        "第一问",
        "[recording] 第一问",
        "第二问",
    ]


def test_scorer_reports_per_action_and_escalation():
    results = [
        ConversationResult(
            conversation_id="a",
            expected_label=Action.AI_RESOLVED,
            predicted_label=Action.AI_RESOLVED,
            source="s",
            scenario="faq",
            split="dev",
        ),
        ConversationResult(
            conversation_id="b",
            expected_label=Action.HANDOFF,
            predicted_label=Action.AI_RESOLVED,
            source="s",
            scenario="handoff",
            split="dev",
        ),
    ]
    metrics = score(results)
    assert metrics["n_conversations"] == 2
    assert metrics["per_action"]["AI_RESOLVED"]["support"] == 1
    assert metrics["per_action"]["HANDOFF"]["support"] == 1
    assert metrics["missed_escalation"] == 1
    assert metrics["false_escalation"] == 0


@pytest.mark.asyncio
async def test_runner_smoke_with_fake_provider(ledger, scope):
    conversations = load_seed()[:2]
    app = create_app(
        ledger=ledger,
        providers={
            "cheap": FakeProvider("cheap"),
            "strong": FakeProvider("strong"),
        },
        eval_mode=True,
    )
    runner = EvalRunner(
        app=app,
        ledger=ledger,
        policy=RulePolicy(),
        profile="all_cheap",
    )
    results = await runner.run(conversations)

    assert len(results) == len(conversations)
    assert all(result.turns for result in results)
    assert all(turn.trace_status == "ok" for result in results for turn in result.turns)
    assert all(turn.cost >= 0 for result in results for turn in result.turns)


def test_force_tier_only_in_eval_mode(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    app = create_app(
        ledger=ledger,
        providers={
            "cheap": FakeProvider("cheap"),
            "strong": FakeProvider("strong"),
        },
        eval_mode=True,
    )
    client = TestClient(app)
    body = {
        "messages": [{"role": "user", "content": "会员怎么关闭？"}],
        "stream": False,
        "metadata": {"task": "faq_answer", "scope": scope, "force_tier": "strong"},
    }
    response = client.post("/v1/chat/completions", json=body)
    assert response.status_code == 200
    assert response.json()["metadata"]["provider"] == "strong"

    app_no_eval = create_app(
        ledger=ledger,
        providers={
            "cheap": FakeProvider("cheap"),
            "strong": FakeProvider("strong"),
        },
        eval_mode=False,
    )
    client_no_eval = TestClient(app_no_eval)
    response = client_no_eval.post("/v1/chat/completions", json=body)
    assert response.status_code == 200
    assert response.json()["metadata"]["provider"] == "cheap"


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


def test_policy_selection_obeys_server_and_fallback_uses_other_tier(ledger, scope, monkeypatch):
    # Plan 7: production and evaluation share one pre-generation selection rule.
    from app.routing.attempts import AttemptPlanner
    from app.routing.router import build_catalog
    from app.schemas import ChatMessage

    ledger.ensure_budget(scope, 1000000, "CNY")
    providers = {k: FakeProvider(k) for k in ("cheap", "strong")}
    messages = [{"role": "user", "content": "还是没有解决"}]
    data = {"messages": messages, "metadata": {"scope": scope, "route_profile": "all_strong"}}

    def tier(evaluation):
        client = TestClient(create_app(ledger=ledger, providers=providers, eval_mode=evaluation))
        return client.post("/v1/chat/completions", json=data).json()["metadata"]["provider"]

    monkeypatch.setenv("ROUTING_PROFILE", "rule")
    assert tier(False) == "cheap"
    assert tier(True) == "strong"
    data["metadata"]["route_profile"] = "multi_signal"
    monkeypatch.setenv("ROUTING_PROFILE", "multi_signal")
    assert tier(False) == tier(True) == "strong"
    planner = AttemptPlanner(
        providers, build_catalog(), "faq_answer", [ChatMessage(**messages[0])], 128, "multi_signal"
    )
    assert planner.fallback(planner.primary(None)).route.provider == "cheap"
