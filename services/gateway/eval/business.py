"""Replay user turns through Spring Boot. Labels are only read by scoring."""

from __future__ import annotations

import argparse
import asyncio
import json
import math
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from pathlib import Path

import httpx

from .identity import digest, input_hash, run_id_or_new, validate_samples
from .run import load_conversations
from .runner import ConversationResult, TurnResult
from .schema import Action, Conversation, Turn
from .scorer import score

ACTIONS = {
    "ANSWER": (Action.AI_RESOLVED, "ACTIVE"),
    "CLARIFY": (Action.CLARIFY, "WAITING_USER"),
    "DRAFT_TICKET": (Action.DRAFT_TICKET, "WAITING_CONFIRM"),
    "HANDOFF": (Action.HANDOFF, "WAITING_HUMAN"),
    "REFUSE": (Action.REFUSED, "ACTIVE"),
}


class ContractError(Exception):
    pass


def require(condition: bool, code: str) -> None:
    if not condition:
        raise ContractError(code)


@dataclass
class ObservedTurn(TurnResult):
    source_ids: list[str] = field(default_factory=list)
    evidence_hit: bool | None = None
    status: str = ""
    reason: str | None = None
    cost_known: bool = True
    ticket_id: str | None = None


@dataclass
class BusinessResult(ConversationResult):
    planned: int = 0
    expected_fields: dict = field(default_factory=dict)


class BusinessRunner:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        run_id: str | None = None,
        before_turn: Callable[[], Awaitable[None]] | None = None,
        on_turn: Callable[[Conversation, ObservedTurn], Awaitable[None]] | None = None,
    ) -> None:
        self.run_id = run_id_or_new(run_id)
        self.client = client
        self.before_turn = before_turn
        self.on_turn = on_turn

    async def _api(self, path: str, body: dict | None = None) -> dict:
        response = (
            await self.client.get(path) if body is None else await self.client.post(path, json=body)
        )
        if response.status_code == 409:
            code = response.json().get("code")
            if code == "reconciliation_required":
                exc = ContractError(code)
                exc.request_id = response.headers.get("X-Request-ID")
                raise exc
            if code == "IDEMPOTENCY_CONFLICT":
                raise ContractError("input_conflict")
        require(response.status_code == 200, f"http_{response.status_code}")
        envelope = response.json()
        require(
            isinstance(envelope, dict)
            and envelope.get("success") is True
            and isinstance(envelope.get("data"), dict),
            "invalid_envelope",
        )
        return envelope["data"]

    async def run(self, conversations: list[Conversation]) -> list[BusinessResult]:
        validate_samples(conversations)
        return [await self._conversation(c) for c in conversations]

    async def _conversation(self, sample: Conversation) -> BusinessResult:
        result = BusinessResult(
            sample.conversation_id,
            sample.final_label,
            Action.UNRESOLVED,
            source=sample.source,
            scenario=sample.scenario,
            split=sample.split,
            label_source=sample.label_source,
            planned=len(sample.user_turns),
            expected_fields=sample.ticket_fields.model_dump(exclude_none=True),
        )
        require(result.planned > 0, "conversation_without_user")
        tickets: set[str] = set()
        session = ""
        key = digest("business", self.run_id, sample.conversation_id)
        for n, user in enumerate(sample.user_turns, 1):
            if self.before_turn:
                await self.before_turn()
            turn = ObservedTurn(
                n,
                "",
                user.expected_action,
                Action.UNRESOLVED,
                "business",
                "",
                None,
                0,
                0,
                None,
                None,
                idempotency_key=digest(key, n),
            )
            result.turns.append(turn)
            try:
                if n == 1:
                    creation = {"idempotencyKey": key, "inputHash": input_hash(sample)}
                    session = (await self._api("/api/sessions", creation))["sessionId"]
                    require(isinstance(session, str) and bool(session), "invalid_session")
                turn.session_id = session
                await self._execute(turn, user, tickets, result.planned)
            except (ContractError, httpx.HTTPError, KeyError, ValueError, TypeError) as exc:
                turn.request_id = getattr(exc, "request_id", turn.request_id)
                turn.error = str(exc) if isinstance(exc, ContractError) else type(exc).__name__
                turn.cost_known = False
                turn.predicted_action = Action.UNRESOLVED
                result.predicted_label = Action.UNRESOLVED
                if self.on_turn:
                    await self.on_turn(sample, turn)
                break
            result.predicted_label = turn.predicted_action
            if self.on_turn:
                await self.on_turn(sample, turn)
            if turn.status in ("WAITING_HUMAN", "CLOSED"):
                break
        return result

    async def _execute(
        self, turn: ObservedTurn, user: Turn, tickets: set[str], planned: int
    ) -> None:
        sid, n = turn.session_id, turn.turn_id
        path = f"/api/sessions/{sid}"
        started = time.perf_counter()
        data = await self._api(
            path + "/messages",
            {
                "turnId": n,
                "content": user.text,
                "idempotencyKey": turn.idempotency_key,
            },
        )
        turn.latency_ms = int((time.perf_counter() - started) * 1000)
        require(data["sessionId"] == sid and data["turnId"] == n, "turn_mismatch")
        action, status = ACTIONS[data["action"]]
        turn.business_trace_id = data["businessTraceId"]
        require(bool(turn.business_trace_id), "no_business_trace")
        saved = await self._api(f"{path}/turns/{n}")
        require(saved["status"] == "COMPLETED" and saved["response"] == data, "snapshot_mismatch")
        view = await self._api(path)
        require(view["sessionId"] == sid and data["sessionStatus"] == status, "session_mismatch")
        # A later committed reply makes the live session an invalid historical oracle.
        historical = any(
            m["role"] == "assistant" and m["turnId"] > n for m in view.get("messages", [])
        )
        if historical:
            require(n < planned and status != "WAITING_HUMAN", "unexpected_later_turn")
        else:
            require(view["status"] == status, "session_mismatch")
            require(view["handoffState"] == data["handoffState"], "handoff_mismatch")
        turn.status = status
        turn.reason = data.get("decisionReason")
        turn.handoff_state = data["handoffState"]
        handoff = "REQUESTED" if action == Action.HANDOFF else "none"
        require(turn.handoff_state == handoff, "handoff_mismatch")
        turn.ticket_id = data["ticketId"]
        if action == Action.DRAFT_TICKET:
            require(bool(turn.ticket_id), "no_ticket")
            ticket = await self._api(f"/api/tickets/{turn.ticket_id}")
            require(
                ticket["id"] == turn.ticket_id
                and ticket["sessionId"] == sid
                and ticket["status"] == "DRAFT"
                and isinstance(ticket["fields"], dict)
                and ticket["fields"] == data["ticketFields"],
                "ticket_mismatch",
            )
            turn.ticket_fields = ticket["fields"]
            tickets.add(turn.ticket_id)
        else:
            require(turn.ticket_id is None, "unexpected_ticket")
        turn.ticket_count = len(tickets)
        # The message counts the ticket associated with this turn only.
        require(
            data["ticketCount"] == int(turn.ticket_id is not None), "turn_ticket_count_mismatch"
        )
        if not historical:
            require(view["ticketCount"] == turn.ticket_count, "ticket_count_mismatch")
        turn.request_id = data["gatewayRequestId"]
        turn.source_ids = [s["id"] for s in data["sources"]]
        if action == Action.AI_RESOLVED:
            require(bool(turn.request_id and turn.source_ids), "missing_answer_evidence")
            trace = await self._api(f"/api/traces/{turn.request_id}")
            require(
                trace["request_id"] == turn.request_id and trace["session_id"] == sid,
                "trace_mismatch",
            )
            turn.trace_status = trace["status"]
            require(turn.trace_status in ("ok", "ok_unknown_usage"), "trace_failed")
            turn.cost_known = turn.trace_status == "ok"
            require(
                trace["currency"] == "CNY"
                and math.isfinite(trace["total_cost"])
                and trace["total_cost"] >= 0,
                "invalid_cost",
            )
            if turn.cost_known:
                turn.cost = trace["total_cost"]
        else:
            require(turn.request_id is None and not turn.source_ids, "unexpected_gateway")
        turn.predicted_action = action
        if user.evidence_ids:
            turn.evidence_hit = set(user.evidence_ids).issubset(turn.source_ids)
        if user.answer_points:
            turn.answer_hit = action == Action.AI_RESOLVED and any(
                point in data["reply"] for point in user.answer_points
            )


def business_metrics(results: list[BusinessResult]) -> dict:
    metrics = score(results)
    turns = [t for r in results for t in r.turns]
    # Compare only annotated fields on the last draft in each labelled conversation.
    support = predicted = hits = 0
    for result in results:
        fields = next((t.ticket_fields for t in reversed(result.turns) if t.ticket_fields), {})
        for key, value in result.expected_fields.items():
            support += 1
            predicted += fields.get(key) is not None
            hits += fields.get(key) == value
    errors = sum(t.error is not None for t in turns)
    mismatches = sum(
        t.error is None
        and t.expected_action is not None
        and t.expected_action != t.predicted_action
        for t in turns
    )
    skipped = sum(r.planned - len(r.turns) for r in results)
    after_error = sum(r.planned - len(r.turns) for r in results if r.turns and r.turns[-1].error)
    unknown = sum(not t.cost_known for t in turns)
    total = sum(round(t.cost * 1_000_000) for t in turns if t.cost_known) / 1_000_000
    metrics.update(
        cost_total=total,
        cost_avg=total / len(results) if results and not unknown else None,
        turn_mismatches=mismatches,
        skipped_after_error=after_error,
        skipped_after_handoff=skipped - after_error,
        regression_failed=bool(
            errors
            or mismatches
            or skipped
            or unknown
            or hits != support
            or metrics["accuracy"] != 1
            or any(t.evidence_hit is False for t in turns)
        ),
        target="java_http",
        provider_mode="server_configured",
        planned_turns=sum(r.planned for r in results),
        skipped_turns=skipped,
        contract_errors=errors,
        unknown_cost_turns=unknown,
        evidence_support=sum(t.evidence_hit is not None for t in turns),
        evidence_hits=sum(t.evidence_hit is True for t in turns),
        field_support=support,
        field_matches=hits,
        field_f1=2 * hits / (support + predicted) if support else None,
        observations=[
            dict(
                conversation_id=r.conversation_id,
                turn_id=t.turn_id,
                session_id=t.session_id,
                action=t.predicted_action.value,
                expected=t.expected_action,
                status=t.status,
                decision_reason=t.reason,
                ticket_count=t.ticket_count,
                ticket_id=t.ticket_id,
                handoff=t.handoff_state,
                business_trace_id=t.business_trace_id,
                request_id=t.request_id,
                trace_status=t.trace_status,
                source_ids=t.source_ids,
                evidence_hit=t.evidence_hit,
                cost=t.cost if t.cost_known else None,
                latency_ms=t.latency_ms,
                error=t.error,
            )
            for r in results
            for t in r.turns
        ],
    )
    return metrics


def markdown(m: dict) -> str:
    f1 = f"{m['field_f1']:.3f}" if m["field_support"] else "无标注"
    lines = [
        "# Java 业务链路回放",
        f"运行 ID `{m['run_id']}`" if "run_id" in m else "",
        "",
        "服务端决定 Provider。动作匹配仅验证决策，模型质量需要独立评测。",
        "每类不足 30 段的结果均为探索性。",
        "",
        f"- 会话 {m['n_conversations']}，最终动作匹配率 {m['accuracy']:.1%}",
        f"- 执行 {m['n_turns']} / {m['planned_turns']} 轮，跳过 {m['skipped_turns']} 轮",
        f"- 转人工后跳过 {m['skipped_after_handoff']} 轮，错误后跳过 {m['skipped_after_error']} 轮",
        f"- 协议或执行错误 {m['contract_errors']} 轮，已执行动作不符 {m['turn_mismatches']} 轮",
        f"- 按最终标签统计工单漏建 / 误建 {m['ticket_missed']} / {m['ticket_false']}",
        f"- 按最终标签统计转人工漏触发 / 误触发 {m['handoff_missed']} / {m['handoff_false']}",
        f"- 预期来源全部命中 {m['evidence_hits']} / {m['evidence_support']}",
        f"- 标注字段精确匹配 {m['field_matches']} / {m['field_support']}，F1 {f1}",
        f"- 已知成本 {m['cost_total']:.6f} CNY，费用未知 {m['unknown_cost_turns']} 轮",
        f"- 消息请求耗时 P95 {m['latency_p95_ms']} ms",
        "",
        "## 需复核的轮次",
        "",
    ]
    for t in m["observations"]:
        if t["error"] or t["evidence_hit"] is False or t["expected"] not in (None, t["action"]):
            lines.append(
                f"- {t['conversation_id']} / {t['turn_id']} · {t['expected']} → "
                f"{t['action']} · {t['error'] or t['decision_reason'] or '检查动作或资料'}"
            )
    return "\n".join(lines) + "\n"


async def run(args: argparse.Namespace) -> None:
    samples = load_conversations(args.dataset, args.split)
    run_id = run_id_or_new(args.run_id)
    print(f"run_id={run_id}", flush=True)
    async with httpx.AsyncClient(base_url=args.base_url, timeout=90, trust_env=False) as client:
        metrics = business_metrics(await BusinessRunner(client, run_id=run_id).run(samples))
    metrics["run_id"] = run_id
    output = args.output
    output.parent.mkdir(parents=True, exist_ok=True)
    output.with_suffix(".json").write_text(json.dumps(metrics, ensure_ascii=False, indent=2))
    output.with_suffix(".md").write_text(markdown(metrics), encoding="utf-8")
    print(markdown(metrics))
    if metrics["contract_errors"] or (args.strict and metrics["regression_failed"]):
        raise SystemExit(1)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Replay against an isolated Java test deployment")
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--run-id", help="resume this evaluation, default creates a new run")
    parser.add_argument("--dataset", type=Path, default=Path("eval/datasets/business"))
    parser.add_argument(
        "--strict",
        action="store_true",
        help="fail on action, evidence, field, cost or coverage regressions",
    )
    parser.add_argument("--split", choices=["dev", "holdout"])
    parser.add_argument("--output", type=Path, default=Path("eval/reports/business.md"))
    asyncio.run(run(parser.parse_args()))
