from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field

import httpx
from starlette.concurrency import run_in_threadpool

from app.config import settings
from app.ledger import Ledger
from app.ledger.money import to_micros

from . import remote
from .identity import digest, input_hash, run_id_or_new, validate_samples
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
    tier: str | None = None
    route_reason: str | None = None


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
        app=None,
        ledger: Ledger | None = None,
        runtime: dict | None = None,
        policy: RulePolicy,
        profile: str = "rule",
        run_id: str | None = None,
        budget: str = "1.00",
        max_output_tokens: int = 128,
        before_turn: Callable[[], Awaitable[None]] | None = None,
        on_turn: Callable[[Conversation, TurnResult], Awaitable[None]] | None = None,
        trace_headers: dict[str, str] | None = None,
    ) -> None:
        self.run_id = run_id_or_new(run_id)
        self.runtime = runtime
        self.app = app
        self.ledger = ledger
        self.policy = policy
        self.profile = profile
        self.budget_micros = to_micros(budget)
        self.max_output_tokens = max_output_tokens
        self.before_turn = before_turn
        self.on_turn = on_turn
        self.trace_headers = trace_headers or {}

    def _forced_tier(self, decision: PolicyDecision) -> str | None:
        if self.profile == "all_cheap":
            return "cheap"
        if self.profile == "all_strong":
            return "strong"
        return decision.force_tier

    async def run(self, conversations: list[Conversation]) -> list[ConversationResult]:
        validate_samples(conversations)
        if self.runtime is not None:
            providers = self.runtime["models"]
            session = remote.client(self.runtime, self.trace_headers)
        else:
            # In-process reference is available only through explicit test injection.
            if self.app is None or self.ledger is None:
                raise ValueError("provide a Go runtime or an explicit reference fixture")
            providers = {
                tier: (
                    type(provider).__name__,
                    getattr(provider, "base_url", None),
                    self.app.state.catalog[tier].model,
                )
                for tier, provider in self.app.state.providers.items()
            }
            session = httpx.AsyncClient(
                transport=httpx.ASGITransport(app=self.app),
                base_url="http://eval",
                timeout=30.0,
                headers=self.trace_headers,
            )
        results: list[ConversationResult] = []
        async with session as client:
            for conversation in conversations:
                scope = "eval_" + digest("gateway", self.run_id, conversation.conversation_id)
                fingerprint = input_hash(
                    conversation,
                    profile=self.profile,
                    policy=self.policy.name,
                    providers=providers,
                    budget=self.budget_micros,
                    max_output_tokens=self.max_output_tokens,
                    prompt=self.runtime["prompt"]
                    if self.runtime
                    else settings.default_prompt_version,
                    currency=self.runtime["currency"] if self.runtime else settings.currency,
                    **({"revision": self.runtime["revision"]} if self.runtime else {}),
                )
                if self.runtime:
                    response = await client.post(
                        "/internal/eval/budget",
                        json={"scope": scope, "limit": self.budget_micros, "hash": fingerprint},
                    )
                    if response.status_code == 409:
                        raise ValueError("evaluation input changed, use a new run ID")
                    response.raise_for_status()
                else:
                    assert self.ledger is not None
                    await run_in_threadpool(
                        self.ledger.ensure_budget,
                        scope,
                        self.budget_micros,
                        settings.currency,
                        eval_input_hash=fingerprint,
                    )
                history: list[dict] = []
                turn_results: list[TurnResult] = []
                session_id = scope
                for turn in conversation.user_turns:
                    if self.before_turn:
                        await self.before_turn()
                    decision = self.policy.decide(turn.text, history)
                    force_tier = self._forced_tier(decision)
                    idempotency_key = digest(scope, turn.turn_id)
                    messages = history + [{"role": "user", "content": turn.text}]
                    metadata = {
                        "task": decision.task,
                        "scope": scope,
                        "route_profile": self.profile,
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
                        failed_turn = TurnResult(
                            turn_id=turn.turn_id,
                            text=turn.text,
                            expected_action=turn.expected_action,
                            predicted_action=Action.UNRESOLVED,
                            task=decision.task,
                            response="",
                            request_id=response.headers.get("X-Request-ID"),
                            cost=0.0,
                            latency_ms=0,
                            answer_hit=None,
                            trace_status=None,
                            session_id=session_id,
                            idempotency_key=idempotency_key,
                            error=(
                                "reconciliation_required"
                                if response.status_code == 409
                                and response.json().get("detail") == "reconciliation_required"
                                else f"http_{response.status_code}"
                            ),
                        )
                        turn_results.append(failed_turn)
                        if self.on_turn:
                            await self.on_turn(conversation, failed_turn)
                        # Later keys must not commit a history containing a failed turn.
                        break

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
                            tier=meta.get("provider"),
                            route_reason=meta.get("route_reason"),
                            request_id=request_id,
                            cost=float(meta.get("cost", 0.0)),
                            latency_ms=int(meta.get("latency_ms", 0)),
                            answer_hit=answer_hit,
                            trace_status=trace_status,
                            session_id=session_id,
                            idempotency_key=idempotency_key,
                        )
                    )
                    if self.on_turn:
                        await self.on_turn(conversation, turn_results[-1])
                    history.extend(
                        [
                            {"role": "user", "content": turn.text},
                            {"role": "assistant", "content": content},
                        ]
                    )

                predicted_label = (
                    turn_results[-1].predicted_action if turn_results else Action.UNRESOLVED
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
