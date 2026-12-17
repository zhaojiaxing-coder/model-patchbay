from __future__ import annotations

from evaluation_cases import load_seed

from eval.policy import RulePolicy
from eval.runner import ConversationResult
from eval.schema import Action
from eval.scorer import score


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
