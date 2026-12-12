from __future__ import annotations

from dataclasses import dataclass, field
from uuid import uuid4

import httpx
from starlette.concurrency import run_in_threadpool

from app.ledger import Ledger
from app.ledger.money import to_micros

from .policy import PolicyDecision, RulePolicy
from .schema import Action, Conversation


@dataclass
class TurnResult:
    turn_id: int
    text: str
    expected_action: Action | None
    predicted_action: Action
    task: str
    response: str
    request_id: str | None
    cost: float
    latency_ms: int
    answer_hit: bool | None
    trace_status: str | None
    session_id: str = ""
    idempotency_key: str = ""
    ticket_count: int = 0
    ticket_fields: dict | None = None
    handoff_state: str = "none"
    business_trace_id: str | None = None
    error: str | None = None


@dataclass
class ConversationResult:
    conversation_id: str
    expected_label: Action
    predicted_label: Action
    source: str = ""
    scenario: str = ""
    split: str = ""
    label_source: str = ""
    turns: list[TurnResult] = field(default_factory=list)

    @property
    def total_cost(self) -> float:
        return sum(turn.cost for turn in self.turns)

    @property
    def max_latency_ms(self) -> int:
        return max((turn.latency_ms for turn in self.turns), default=0)


class EvalRunner:
    def __init__(
        self,
        *,
        app,
        ledger: Ledger,
        policy: RulePolicy,
        profile: str = "rule",
        budget: str = "1.00",
        max_output_tokens: int = 128,
    ) -> None:
        self.app = app
        self.ledger = ledger
        self.policy = policy
        self.profile = profile
        self.budget_micros = to_micros(budget)
        self.max_output_tokens = max_output_tokens

    def _forced_tier(self, decision: PolicyDecision) -> str | None:
        if self.profile == "all_cheap":
            return "cheap"
        if self.profile == "all_strong":
            return "strong"
        return decision.force_tier

    async def run(self, conversations: list[Conversation]) -> list[ConversationResult]:
        results: list[ConversationResult] = []
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=self.app),
            base_url="http://eval",
            timeout=30.0,
        ) as client:
            for conversation in conversations:
                scope = f"eval_{conversation.conversation_id}_{uuid4().hex[:8]}"
                await run_in_threadpool(
                    self.ledger.ensure_budget, scope, self.budget_micros, "CNY"
                )
                history: list[dict] = []
                turn_results: list[TurnResult] = []
                session_id = scope
                for turn in conversation.user_turns:
                    decision = self.policy.decide(turn.text, history)
                    force_tier = self._forced_tier(decision)
                    idempotency_key = f"{conversation.conversation_id}:{turn.turn_id}"
                    messages = history + [{"role": "user", "content": turn.text}]
                    metadata = {
                        "task": decision.task,
                        "scope": scope,
                        "session_id": session_id,
                        "turn_id": turn.turn_id,
                        "idempotency_key": idempotency_key,
                        "max_output_tokens": self.max_output_tokens,
                    }
                    if force_tier is not None:
                        metadata["force_tier"] = force_tier
                    body = {
                        "model": None,
                        "messages": messages,
                        "stream": False,
                        "metadata": metadata,
                    }
                    response = await client.post("/v1/chat/completions", json=body)
                    if response.status_code != 200:
                        turn_results.append(
                            TurnResult(
                                turn_id=turn.turn_id,
                                text=turn.text,
                                expected_action=turn.expected_action,
                                predicted_action=Action.UNRESOLVED,
                                task=decision.task,
                                response="",
                                request_id=None,
                                cost=0.0,
                                latency_ms=0,
                                answer_hit=None,
                                trace_status=None,
                                session_id=session_id,
                                idempotency_key=idempotency_key,
                                error=f"http_{response.status_code}: {response.text[:200]}",
                            )
                        )
                        history.extend(
                            [
                                {"role": "user", "content": turn.text},
                                {"role": "assistant", "content": "[error]"},
                            ]
                        )
                        continue

                    data = response.json()
                    content = data["choices"][0]["message"]["content"]
                    meta = data.get("metadata", {})
                    request_id = meta.get("request_id")
                    trace_status = None
                    if request_id:
                        trace = await client.get(f"/v1/traces/{request_id}")
                        if trace.status_code == 200:
                            trace_status = trace.json().get("status")
                    answer_hit = None
                    if turn.answer_points:
                        answer_hit = any(point in content for point in turn.answer_points)
                    turn_results.append(
                        TurnResult(
                            turn_id=turn.turn_id,
                            text=turn.text,
                            expected_action=turn.expected_action,
                            predicted_action=decision.action,
                            task=decision.task,
                            response=content,
                            request_id=request_id,
                            cost=float(meta.get("cost", 0.0)),
                            latency_ms=int(meta.get("latency_ms", 0)),
                            answer_hit=answer_hit,
                            trace_status=trace_status,
                            session_id=session_id,
                            idempotency_key=idempotency_key,
                        )
                    )
                    history.extend(
                        [
                            {"role": "user", "content": turn.text},
                            {"role": "assistant", "content": content},
                        ]
                    )

                predicted_label = (
                    turn_results[-1].predicted_action
                    if turn_results
                    else Action.UNRESOLVED
                )
                results.append(
                    ConversationResult(
                        conversation_id=conversation.conversation_id,
                        expected_label=conversation.final_label,
                        predicted_label=predicted_label,
                        source=conversation.source,
                        scenario=conversation.scenario,
                        split=conversation.split,
                        label_source=conversation.label_source,
                        turns=turn_results,
                    )
                )
        return results
