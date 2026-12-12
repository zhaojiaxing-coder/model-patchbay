"""Evaluation §9: corrupt the observed API state, never the expectations."""

import json
from pathlib import Path

import httpx
import pytest

from eval.business import BusinessRunner, business_metrics
from eval.run import load_conversations
from eval.schema import Action


@pytest.mark.parametrize(
    "fault",
    [
        "extra_ticket",
        "wrong_turn_count",
        "missing_ticket",
        "early_handoff",
        "lost_handoff",
        "wrong_trace",
        "lost_snapshot",
        "wrong_fields",
        "wrong_source",
        "unknown_cost",
        "none",
    ],
)
async def test_real_actions_and_independent_readbacks(fault):
    sample = load_conversations(Path("eval/datasets/business"), None)[0]
    sample.final_label = Action.REFUSED
    received = []
    replies = []

    def handler(req):
        if req.url.path == "/api/sessions":
            data = {"sessionId": "s"}
        elif req.url.path.endswith("/messages"):
            body = json.loads(req.content)
            assert set(body) == {"turnId", "content", "idempotencyKey"}
            received.append(body["turnId"])
            n = len(received)
            data = {
                "turnId": n,
                "sessionId": "s",
                "businessTraceId": str(n),
                "reply": "ok",
                "action": ["ANSWER", "DRAFT_TICKET", "HANDOFF"][n - 1],
                "sessionStatus": ["ACTIVE", "WAITING_CONFIRM", "WAITING_HUMAN"][n - 1],
                "ticketId": "t" if n == 2 else None,
                "ticketFields": {"order_id": "FS123456"} if n == 2 else None,
                "sources": [{"id": "faq-renew" if fault != "wrong_source" else "irrelevant"}]
                if n == 1
                else [],
                "gatewayRequestId": "r" if n == 1 else None,
                "handoffState": "REQUESTED" if n == 3 else "none",
            }
            data["ticketCount"] = int(n == 2 or (n == 3 and fault == "wrong_turn_count"))
            data["decisionReason"] = "mock_decision"
            if fault == "missing_ticket" and n == 2:
                data["ticketId"] = None
            if fault == "early_handoff" and n == 1:
                data.update(
                    action="HANDOFF",
                    sessionStatus="WAITING_HUMAN",
                    handoffState="REQUESTED",
                    gatewayRequestId=None,
                    sources=[],
                )
            replies.append(data)
        elif "/turns/" in req.url.path:
            data = {
                "status": "COMPLETED",
                "response": {} if fault == "lost_snapshot" else replies[-1],
            }
        elif "/tickets/" in req.url.path:
            data = {
                "sessionId": "s",
                "id": "t",
                "status": "DRAFT",
                "fields": {} if fault == "wrong_fields" else replies[-1]["ticketFields"],
            }
        elif "/traces/" in req.url.path:
            data = {
                "session_id": "bad" if fault == "wrong_trace" else "s",
                "request_id": "r",
                "total_cost": 0.0 if fault == "unknown_cost" else 0.1,
                "currency": "CNY",
                "status": "ok_unknown_usage" if fault == "unknown_cost" else "ok",
            }
        else:
            data = {
                "sessionId": "s",
                "status": replies[-1]["sessionStatus"],
                "ticketCount": int(len(replies) >= 2) + int(fault == "extra_ticket"),
                "handoffState": "none" if fault == "lost_handoff" else replies[-1]["handoffState"],
            }
        return httpx.Response(200, json={"success": True, "data": data})

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(handler), base_url="http://test"
    ) as c:
        results = await BusinessRunner(c).run([sample])
    metrics = business_metrics(results)
    assert metrics["accuracy"] == 0
    if fault == "early_handoff":
        assert received == [1]
        assert metrics["skipped_after_handoff"] == 2
        assert metrics["contract_errors"] == 0
        assert metrics["turn_mismatches"] == 1
        assert metrics["evidence_hits"] == 0
    elif fault in ("none", "wrong_source", "unknown_cost"):
        assert received == [1, 2, 3]
        assert results[0].predicted_label == Action.HANDOFF
        assert metrics["evidence_hits"] == int(fault != "wrong_source")
        assert metrics["unknown_cost_turns"] == int(fault == "unknown_cost")
        assert metrics["contract_errors"] == 0
    else:
        assert metrics["contract_errors"] > 0
        assert metrics["skipped_after_handoff"] == 0
        assert metrics["skipped_after_error"] == 3 - len(received)
    assert metrics["regression_failed"]


def test_strict_gate_checks_intermediate_actions_evidence_fields_and_unknown_cost():
    from eval.business import BusinessResult, ObservedTurn

    result = BusinessResult("demo", Action.HANDOFF, Action.HANDOFF, planned=2)
    result.turns = [
        ObservedTurn(1, "", Action.DRAFT_TICKET, Action.CLARIFY, "", "", None, 0, 0, None, None),
        ObservedTurn(2, "", Action.HANDOFF, Action.HANDOFF, "", "", None, 0, 0, None, None),
    ]
    first = result.turns[0]
    assert business_metrics([result])["regression_failed"]
    first.predicted_action = Action.DRAFT_TICKET
    assert not business_metrics([result])["regression_failed"]
    first.evidence_hit = False
    assert business_metrics([result])["regression_failed"]
    first.evidence_hit = None
    first.cost_known = False
    first.cost = 10
    assert business_metrics([result])["regression_failed"]
    assert business_metrics([result])["cost_total"] == 0
    first.cost_known = True
    result.expected_fields = {"order_id": "FS123456"}
    assert business_metrics([result])["regression_failed"]
    first.ticket_fields = result.expected_fields
    assert not business_metrics([result])["regression_failed"]
