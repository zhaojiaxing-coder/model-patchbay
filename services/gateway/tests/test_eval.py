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
    dev_groups = {
        item.template_family for item in conversations if item.split == "dev"
    }
    holdout_groups = {
        item.template_family for item in conversations if item.split == "holdout"
    }
    assert dev_groups
    assert holdout_groups
    assert not (dev_groups & holdout_groups)


def test_crosswoz_labels_come_from_dialog_act():
    crosswoz = [
        item for item in load_seed() if item.source_type == "crowd_task"
    ]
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
