from __future__ import annotations

import time
from dataclasses import dataclass, field
from typing import Any

from app.enums import TraceStatus, UsageSource
from app.execution.streaming.io import StreamIO
from app.ledger import Ledger
from app.providers import StreamEvent
from app.routing.attempts import AttemptPlan
from app.routing.pricing import cost_micros


@dataclass
class StreamAccounting:
    """Own the pending DB write and its cleanup independently of terminal frame delivery."""

    ledger: Ledger
    request_id: str
    session_id: str | None
    task: str
    currency: str
    prompt_version: str
    started: float
    io: StreamIO = field(default_factory=StreamIO)
    route_reason: str = ""
    actual_micros: int = 0
    overage_micros: int = 0
    closed: bool = False

    async def release(self, plan: AttemptPlan) -> None:
        await self.io.run(
            self.ledger.release,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
        )

    async def _mark_unknown(
        self,
        plan: AttemptPlan,
        trace: dict[str, Any] | None = None,
    ) -> None:
        await self.io.run(
            self.ledger.mark_unknown,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            trace=trace,
        )

    async def finish(self, plan: AttemptPlan, event: StreamEvent) -> None:
        if event.usage_source == UsageSource.UNKNOWN:
            status = (
                TraceStatus.INCOMPLETE_UNKNOWN_USAGE
                if event.incomplete
                else TraceStatus.OK_UNKNOWN_USAGE
            )
            await self._mark_unknown(
                plan,
                trace=self.trace(plan, status, 0),
            )
            self.closed = True
            return

        actual_micros = cost_micros(plan.price, event.prompt_tokens, event.completion_tokens)
        attempt = await self.io.run(
            self.ledger.settle,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            actual_micros=actual_micros,
            usage_source=event.usage_source,
            trace=self.trace(
                plan,
                TraceStatus.OK_INCOMPLETE if event.incomplete else TraceStatus.OK,
                actual_micros,
            ),
        )
        self.actual_micros = actual_micros
        self.overage_micros = attempt.overage_micros
        self.closed = True

    async def incomplete(self, plan: AttemptPlan, reason: str) -> None:
        if self.closed:
            return
        status = (
            TraceStatus.PROVIDER_ERROR
            if reason == TraceStatus.UPSTREAM_ERROR
            else TraceStatus.OK_INCOMPLETE
        )
        await self._mark_unknown(
            plan,
            trace=self.trace(plan, status, 0),
        )
        self.closed = True

    async def cleanup(self, plan: AttemptPlan, *, status: str) -> None:
        if self.closed:
            return
        self.closed = True
        await self.io.cleanup(
            self.ledger.mark_unknown,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            trace=self.trace(plan, status, 0),
        )

    def trace(
        self,
        plan: AttemptPlan,
        status: str,
        total_cost_micros: int,
    ) -> dict[str, Any]:
        return {
            "request_id": self.request_id,
            "session_id": self.session_id,
            "task": self.task,
            "route_reason": self.route_reason,
            "provider": plan.route.provider,
            "model": plan.route.model,
            "prompt_version": self.prompt_version,
            "status": status,
            "total_cost_micros": total_cost_micros,
            "currency": self.currency,
            "latency_ms": self._elapsed_ms(),
        }

    async def fallback_unavailable(self, plan: AttemptPlan) -> None:
        await self.io.run(
            self.ledger.save_trace, **self.trace(plan, TraceStatus.FALLBACK_UNAVAILABLE, 0)
        )
        self.closed = True

    def _elapsed_ms(self) -> int:
        return int((time.perf_counter() - self.started) * 1000)
