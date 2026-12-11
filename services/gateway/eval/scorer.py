from __future__ import annotations

from collections import Counter

from .runner import ConversationResult
from .schema import Action

ESCALATION = {Action.DRAFT_TICKET.value, Action.HANDOFF.value}
RESOLVABLE = {Action.AI_RESOLVED.value, Action.CLARIFY.value, Action.REFUSED.value}


def _p95(values: list[int]) -> int:
    if not values:
        return 0
    ordered = sorted(values)
    index = min(len(ordered) - 1, int(round(0.95 * (len(ordered) - 1))))
    return ordered[index]


def score(results: list[ConversationResult]) -> dict:
    actions = [action.value for action in Action]
    confusion = {expected: {predicted: 0 for predicted in actions} for expected in actions}
    for result in results:
        confusion[result.expected_label.value][result.predicted_label.value] += 1

    per_action = {}
    for action in actions:
        tp = confusion[action][action]
        support = sum(confusion[action].values())
        predicted = sum(confusion[expected][action] for expected in actions)
        fp = predicted - tp
        fn = support - tp
        precision = tp / predicted if predicted else 0.0
        recall = tp / support if support else 0.0
        f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
        per_action[action] = {
            "support": support,
            "predicted": predicted,
            "tp": tp,
            "fp": fp,
            "fn": fn,
            "precision": precision,
            "recall": recall,
            "f1": f1,
            "exploratory": 0 < support < 30,
        }

    escalation = [r for r in results if r.expected_label.value in ESCALATION]
    missed = [
        r for r in escalation if r.predicted_label.value not in ESCALATION
    ]
    resolvable = [r for r in results if r.expected_label.value in RESOLVABLE]
    false_escalation = [
        r for r in resolvable if r.predicted_label.value in ESCALATION
    ]

    ticket_expected = [
        r for r in results if r.expected_label == Action.DRAFT_TICKET
    ]
    ticket_missed = [
        r for r in ticket_expected if r.predicted_label != Action.DRAFT_TICKET
    ]
    ticket_false = [
        r
        for r in results
        if r.expected_label != Action.DRAFT_TICKET
        and r.predicted_label == Action.DRAFT_TICKET
    ]
    handoff_expected = [r for r in results if r.expected_label == Action.HANDOFF]
    handoff_missed = [
        r for r in handoff_expected if r.predicted_label != Action.HANDOFF
    ]
    handoff_false = [
        r
        for r in results
        if r.expected_label != Action.HANDOFF
        and r.predicted_label == Action.HANDOFF
    ]

    turns = [turn for result in results for turn in result.turns]
    labelled_turns = [turn for turn in turns if turn.expected_action is not None]
    turn_hits = [
        turn
        for turn in labelled_turns
        if turn.expected_action is not None
        and turn.predicted_action.value == turn.expected_action.value
    ]
    answer_turns = [turn for turn in turns if turn.answer_hit is not None]
    answer_hits = [turn for turn in answer_turns if turn.answer_hit]

    return {
        "n_conversations": len(results),
        "n_turns": len(turns),
        "accuracy": (
            sum(1 for result in results if result.expected_label == result.predicted_label)
            / len(results)
            if results
            else 0.0
        ),
        "turn_accuracy": len(turn_hits) / len(labelled_turns) if labelled_turns else 0.0,
        "per_action": per_action,
        "confusion": confusion,
        "missed_escalation": len(missed),
        "missed_escalation_rate": len(missed) / len(escalation) if escalation else 0.0,
        "false_escalation": len(false_escalation),
        "false_escalation_rate": (
            len(false_escalation) / len(resolvable) if resolvable else 0.0
        ),
        "ticket_missed": len(ticket_missed),
        "ticket_missed_rate": (
            len(ticket_missed) / len(ticket_expected) if ticket_expected else 0.0
        ),
        "ticket_false": len(ticket_false),
        "handoff_missed": len(handoff_missed),
        "handoff_missed_rate": (
            len(handoff_missed) / len(handoff_expected) if handoff_expected else 0.0
        ),
        "handoff_false": len(handoff_false),
        "cost_total": sum(result.total_cost for result in results),
        "cost_avg": (
            sum(result.total_cost for result in results) / len(results)
            if results
            else 0.0
        ),
        "latency_p95_ms": _p95([turn.latency_ms for turn in turns]),
        "answer_support": len(answer_turns),
        "answer_hit_rate": len(answer_hits) / len(answer_turns) if answer_turns else 0.0,
        "source_counts": dict(Counter(result.source for result in results)),
        "label_source_counts": dict(
            Counter(result.label_source for result in results)
        ),
        "failed_samples": [
            {
                "conversation_id": result.conversation_id,
                "expected": result.expected_label.value,
                "predicted": result.predicted_label.value,
                "scenario": result.scenario,
                "turns": [
                    {
                        "text": turn.text,
                        "expected": turn.expected_action.value if turn.expected_action else None,
                        "predicted": turn.predicted_action.value,
                        "response": turn.response[:200],
                        "error": turn.error,
                    }
                    for turn in result.turns
                ],
            }
            for result in results
            if result.expected_label != result.predicted_label
        ][:10],
    }


def report_markdown(
    metrics: dict,
    results: list[ConversationResult],
    provider_mode: str = "unknown",
) -> str:
    lines = ["# M3 Evaluation Report", ""]
    if provider_mode == "fake":
        lines.extend(
            [
                "> **Smoke mode:** providers are FakeProvider. Action accuracy validates",
                "> the harness only; it is not evidence of model quality.",
                "",
            ]
        )
    lines.extend(
        [
            f"- Conversations: {metrics['n_conversations']}",
            f"- Turns: {metrics['n_turns']}",
            f"- Conversation accuracy: {metrics['accuracy']:.3f}",
            f"- Turn accuracy: {metrics['turn_accuracy']:.3f}",
            (
                f"- Missed escalation: {metrics['missed_escalation']} "
                f"({metrics['missed_escalation_rate']:.3f})"
            ),
            (
                f"- False escalation: {metrics['false_escalation']} "
                f"({metrics['false_escalation_rate']:.3f})"
            ),
            (
                f"- Ticket missed / false: {metrics['ticket_missed']} / "
                f"{metrics['ticket_false']}"
            ),
            (
                f"- Handoff missed / false: {metrics['handoff_missed']} / "
                f"{metrics['handoff_false']}"
            ),
            f"- Cost total / avg: {metrics['cost_total']:.6f} / "
            f"{metrics['cost_avg']:.6f}",
            f"- Latency P95: {metrics['latency_p95_ms']} ms",
            f"- Answer hit rate: {metrics['answer_hit_rate']:.3f} "
            f"(n={metrics['answer_support']})",
            "",
            "## Per-action",
            "",
            "| Action | Support | Precision | Recall | F1 | Exploratory |",
            "|---|---:|---:|---:|---:|---|",
        ]
    )
    for action, item in metrics["per_action"].items():
        lines.append(
            f"| {action} | {item['support']} | {item['precision']:.3f} | "
            f"{item['recall']:.3f} | {item['f1']:.3f} | {item['exploratory']} |"
        )

    lines.extend(["", "## Sources", ""])
    for source, count in metrics["source_counts"].items():
        lines.append(f"- {source}: {count}")
    lines.extend(["", "## Label sources", ""])
    for source, count in metrics["label_source_counts"].items():
        lines.append(f"- {source}: {count}")
    lines.extend(
        [
            "",
            "## Data provenance",
            "",
            "- CrossWOZ: crowd_task, CC-BY-4.0; labels from dialog_act.",
            "- public FAQ paraphrase: faq_rewrite, manual seed labels, not real user logs.",
            "- Seed size is small; support < 30 is exploratory, not a stable benchmark.",
            "",
            "## M4 pending",
            "",
            "- Ticket field F1, JSON compliance, draft acceptance.",
            "- Java API session/ticket/handoff state assertions.",
            "- Route overhead token/latency cost.",
        ]
    )

    lines.extend(["", "## Failed samples (max 10)", ""])
    if not metrics["failed_samples"]:
        lines.append("None.")
    for sample in metrics["failed_samples"]:
        lines.append(
            f"- `{sample['conversation_id']}` expected={sample['expected']} "
            f"predicted={sample['predicted']} scenario={sample['scenario']}"
        )
        for turn in sample["turns"]:
            lines.append(
                f"  - {turn['text'][:80]} -> {turn['predicted']} "
                f"(expected {turn['expected']})"
            )
            if turn["error"]:
                lines.append(f"    - error: {turn['error']}")

    lines.extend(
        [
            "",
            "> Support < 30 is marked exploratory. Do not treat these numbers as stable.",
            "",
        ]
    )
    return "\n".join(lines)
