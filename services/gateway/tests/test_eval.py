from __future__ import annotations

import pytest
from evaluation_cases import RecordingProvider, load_seed
from fastapi.testclient import TestClient

from app.ledger.money import to_micros
from app.main import create_app
from app.providers import FakeProvider
from eval.policy import RulePolicy
from eval.runner import EvalRunner
from eval.schema import Action, Conversation, Turn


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
