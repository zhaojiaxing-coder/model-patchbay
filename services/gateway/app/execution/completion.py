"""One non-streaming completion, including idempotency and accounting."""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field
from typing import Any
from uuid import uuid4

from starlette.concurrency import run_in_threadpool

from app.enums import TraceStatus, UsageSource
from app.ledger import DuplicateRequest, Ledger
from app.ledger.money import as_float
from app.providers import ProviderError, ProviderResult
from app.resilience import (
    LocalResilience,
    OutboundControlUnavailable,
    OutboundDenied,
    Permit,
    Resilience,
)
from app.routing.attempts import AttemptPlan, AttemptPlanner
from app.routing.pricing import cost_micros
from app.schemas import ChatMessage, ChatOptions, ChatResponse, Choice, Usage
from app.telemetry import PROVIDER_CALLS, tracer


class InProgress(Exception):
    """Another request owns the same scope and idempotency key."""


class ReconciliationRequired(Exception):
    """The provider may have billed a call without a replayable snapshot."""


class AdapterError(Exception):
    """An unexpected adapter failure whose details must stay internal."""


logger = logging.getLogger(__name__)


@dataclass
class Completion:
    ledger: Ledger
    planner: AttemptPlanner
    options: ChatOptions
    currency: str
    resilience: Resilience = field(default_factory=LocalResilience)
    request_id: str = field(default_factory=lambda: f"req_{uuid4().hex}", init=False)

    async def run(self) -> ChatResponse | dict[str, Any]:
        key = self.options.idempotency_key
        plan = self.planner.primary(self.options.force_tier)
        try:
            plan, permit = await self._reserve_and_acquire(plan, key)
        except DuplicateRequest as exc:
            previous = exc.previous
            if previous["status"] == "completed":
                return previous["response_json"]
            if previous.get("attempt_status") in ("UNKNOWN", "SETTLED"):
                raise ReconciliationRequired(previous["request_id"]) from exc
            raise InProgress from exc

        started = time.perf_counter()
        with tracer().start_as_current_span("gateway.provider", attributes={
            "provider.name": plan.route.provider, "provider.model": plan.route.model,
            "provider.attempt": plan.attempt_no,
        }):
            try:
                result = await plan.provider.chat(
                    self.planner.messages,
                    plan.route.model,
                    max_tokens=self.options.max_output_tokens,
                )
            except Exception as exc:
                result_type = (
                    "provider_error" if isinstance(exc, ProviderError) else "internal_error"
                )
                PROVIDER_CALLS.labels(plan.route.provider, plan.route.model, result_type).inc()
                await self._finish_permit(
                    permit, exc.breaker_result if isinstance(exc, ProviderError) else None
                )
                status = (
                    TraceStatus.PROVIDER_ERROR
                    if isinstance(exc, ProviderError)
                    else TraceStatus.INTERNAL_ERROR
                )
                await run_in_threadpool(
                    self.ledger.release,
                    request_id=self.request_id,
                    attempt_no=plan.attempt_no,
                    idempotency_key=key,
                    trace=self._trace(plan, started, status, 0),
                )
                if isinstance(exc, ProviderError):
                    raise
                raise AdapterError from exc
        PROVIDER_CALLS.labels(plan.route.provider, plan.route.model, "ok").inc()
        await self._finish_permit(permit, True)
        return await self._finish(plan, result, started)

    async def _reserve_and_acquire(self, plan: AttemptPlan, key: str | None):
        await run_in_threadpool(
            self.ledger.reserve,
            idempotency_key=key,
            **plan.reservation(self.options.scope, self.request_id, self.currency),
        )
        workload = "evaluation" if self.options.scope.startswith("eval_") else "interactive"
        try:
            permit = await self.resilience.acquire(
                self.options.task, plan.route.provider, plan.route.model, workload=workload
            )
            return plan, permit
        except OutboundDenied as denied:
            await run_in_threadpool(self.ledger.release, request_id=self.request_id,
                attempt_no=plan.attempt_no, idempotency_key=key,
                trace=self._trace(plan, time.perf_counter(), denied.code, 0))
            if denied.code == "provider_circuit_open" and plan.attempt_no == 1:
                return await self._reserve_and_acquire(self.planner.fallback(plan), key)
            raise
        except Exception as unavailable:
            await run_in_threadpool(self.ledger.release, request_id=self.request_id,
                attempt_no=plan.attempt_no, idempotency_key=key,
                trace=self._trace(plan, time.perf_counter(), "outbound_control_unavailable", 0))
            raise OutboundControlUnavailable from unavailable

    async def _finish_permit(self, permit: Permit, success: bool | None) -> None:
        try:
            await permit.finish(success)
        except Exception:
            logger.exception("provider resilience result could not be recorded")

    def _trace(
        self, plan: AttemptPlan, started: float, status: TraceStatus, cost: int
    ) -> dict[str, Any]:
        return {
            "session_id": self.options.session_id,
            "task": self.options.task,
            "route_reason": plan.route.reason,
            "provider": plan.route.provider,
            "model": plan.route.model,
            "prompt_version": self.options.prompt_version,
            "status": status,
            "total_cost_micros": cost,
            "currency": self.currency,
            "latency_ms": int((time.perf_counter() - started) * 1000),
        }

    async def _finish(
        self, plan: AttemptPlan, result: ProviderResult, started: float
    ) -> ChatResponse:
        unknown = result.usage_source == UsageSource.UNKNOWN
        status = TraceStatus.OK_UNKNOWN_USAGE if unknown else TraceStatus.OK
        actual_micros = (
            0
            if unknown
            else cost_micros(plan.price, result.prompt_tokens, result.completion_tokens)
        )
        overage_micros = max(0, actual_micros - plan.reservation_micros)
        trace = self._trace(plan, started, status, actual_micros)
        response = ChatResponse(
            id=self.request_id,
            created=int(time.time()),
            model=result.model,
            choices=[Choice(message=ChatMessage(role="assistant", content=result.content))],
            usage=Usage(
                prompt_tokens=result.prompt_tokens,
                completion_tokens=result.completion_tokens,
                total_tokens=result.prompt_tokens + result.completion_tokens,
            ),
            metadata={
                "request_id": self.request_id,
                "provider": plan.route.provider,
                "route_reason": plan.route.reason,
                "prompt_version": self.options.prompt_version,
                "cost": as_float(actual_micros),
                "currency": self.currency,
                "reserved": as_float(plan.reservation_micros),
                "overage": as_float(overage_micros),
                "usage_source": result.usage_source,
                "latency_ms": trace["latency_ms"],
            },
        )

        key = self.options.idempotency_key
        common = dict(
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            trace=trace,
            idempotency_key=key,
            response_json=response.model_dump(mode="json") if key is not None else None,
        )
        if unknown:
            await run_in_threadpool(self.ledger.mark_unknown, **common)
        else:
            await run_in_threadpool(
                self.ledger.settle,
                actual_micros=actual_micros,
                usage_source=result.usage_source,
                **common,
            )
        return response
