from __future__ import annotations

import asyncio
import json
import time
from collections.abc import AsyncIterator
from contextlib import suppress
from dataclasses import dataclass
from typing import Any
from uuid import uuid4

from starlette.concurrency import run_in_threadpool

from .enums import Tier, TraceStatus, UsageSource
from .ledger import Ledger, LedgerError
from .money import as_float
from .pricing import Price, cost_micros, estimate_prompt_tokens, max_cost_micros, price_for
from .providers import Provider, ProviderError, StreamEvent
from .router import Route, fallback_route, force_route, route
from .schemas import ChatRequest


@dataclass(frozen=True)
class AttemptPlan:
    route: Route
    provider: Provider
    price: Price
    attempt_no: int
    reservation_micros: int


def sse(event: str, data: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


class StreamingChat:
    """M2 SSE state machine.

    PRE_CONTENT --first visible content--> COMMITTED
    PRE_CONTENT --provider error + no fallback yet--> once, then fallback attempt
    COMMITTED --provider error--> error + done(incomplete=true)
    any --missing done--> done(incomplete=true)
    """

    def __init__(
        self,
        *,
        ledger: Ledger,
        providers: dict[str, Provider],
        catalog: dict,
        request: ChatRequest,
        task: str,
        scope: str,
        prompt_version: str,
        max_output_tokens: int,
        currency: str,
        force_tier: str | None = None,
    ) -> None:
        self.ledger = ledger
        self.providers = providers
        self.catalog = catalog
        self.request = request
        self.task = task
        self.scope = scope
        self.prompt_version = prompt_version
        self.max_output_tokens = max_output_tokens
        self.currency = currency
        self.force_tier = force_tier if force_tier in (Tier.CHEAP, Tier.STRONG) else None

        self.request_id = f"req_{uuid4().hex}"
        self.state = "PRE_CONTENT"
        self.primary: AttemptPlan | None = None
        self.current: AttemptPlan | None = None
        self.final_plan: AttemptPlan | None = None
        self.fallback_used = False
        self.route_reason = ""
        self.finish_reason: str | None = None
        self.usage_source = UsageSource.UNKNOWN
        self.actual_micros = 0
        self.overage_micros = 0
        self.closed = False
        self.terminal_sent = False
        self.ledger_task: asyncio.Task | None = None
        self.cleanup_task: asyncio.Task | None = None
        self.started = time.perf_counter()

    async def prepare(self) -> None:
        primary_route = (
            force_route(self.task, self.force_tier, self.catalog)
            if self.force_tier is not None
            else route(self.task, self.catalog)
        )
        self.primary = self._plan(primary_route, attempt_no=1)
        self.current = self.primary
        self.route_reason = self.primary.route.reason
        await self._reserve(self.primary)

    async def events(self) -> AsyncIterator[str]:
        assert self.current is not None
        plan = self.current
        try:
            while True:
                plan = self.current
                assert plan is not None
                try:
                    async for event in plan.provider.stream(
                        self.request.messages,
                        plan.route.model,
                        max_tokens=self.max_output_tokens,
                    ):
                        if event.kind == "delta":
                            if event.visible:
                                self.state = "COMMITTED"
                            yield self._delta(event)
                        elif event.kind == "done":
                            await self._finish(plan, event)
                            if not self.terminal_sent:
                                self.terminal_sent = True
                                yield self._done(plan, event)
                            return

                    # Provider ended without a terminal done event.
                    await self._incomplete(plan, "missing_done")
                    if not self.terminal_sent:
                        self.terminal_sent = True
                        yield self._error(
                            "missing_done", "upstream stream ended without done"
                        )
                        yield self._done_incomplete("missing_done")
                    return
                except ProviderError as exc:
                    if self.state == "PRE_CONTENT" and not self.fallback_used:
                        self.fallback_used = True
                        await self._release(plan)
                        fallback = self._plan(
                            fallback_route(self.task, self.catalog), attempt_no=2
                        )
                        self.current = fallback
                        self.route_reason = (
                            f"{self.primary.route.reason}; fallback={fallback.route.reason}"
                        )
                        try:
                            await self._reserve(fallback)
                        except LedgerError as reserve_exc:
                            await self._trace(
                                fallback, "fallback_unavailable", 0, incomplete=True
                            )
                            self.closed = True
                            if not self.terminal_sent:
                                self.terminal_sent = True
                                yield self._error(
                                    "fallback_unavailable", str(reserve_exc)
                                )
                                yield self._done_incomplete("fallback_unavailable")
                            return
                        continue

                    await self._incomplete(plan, "upstream_error")
                    if not self.terminal_sent:
                        self.terminal_sent = True
                        yield self._error("upstream_error", str(exc))
                        yield self._done_incomplete("upstream_error")
                    return
                except (asyncio.CancelledError, GeneratorExit):
                    await self._cancel(plan)
                    raise
        except Exception as exc:
            # Adapter or ledger raised something unexpected. Keep the stream
            # contract: cleanup once, then exactly one error + done pair.
            target = self.current or plan
            if not self.closed:
                await self._start_cleanup(target, status=TraceStatus.INTERNAL_ERROR)
            if not self.terminal_sent:
                self.terminal_sent = True
                yield self._error(TraceStatus.INTERNAL_ERROR, str(exc))
                yield self._done_incomplete(TraceStatus.INTERNAL_ERROR)
        finally:
            if not self.closed:
                await self._start_cleanup(self.current or plan, status=TraceStatus.CANCELLED)

    # -- ledger ---------------------------------------------------------

    def _plan(self, chosen: Route, attempt_no: int) -> AttemptPlan:
        price = price_for(chosen.provider, chosen.model)
        prompt_estimate = estimate_prompt_tokens(self.request.messages)
        reservation = max_cost_micros(price, prompt_estimate, self.max_output_tokens)
        return AttemptPlan(
            route=chosen,
            provider=self.providers[chosen.provider],
            price=price,
            attempt_no=attempt_no,
            reservation_micros=reservation,
        )

    async def _run_ledger(self, func, **kwargs: Any):
        task = asyncio.create_task(run_in_threadpool(func, **kwargs))
        self.ledger_task = task
        try:
            return await asyncio.shield(task)
        finally:
            if task.done():
                self.ledger_task = None

    async def _await_pending_ledger(self) -> None:
        task = self.ledger_task
        if task is not None:
            with suppress(BaseException):
                await task
            self.ledger_task = None

    async def _start_cleanup(self, plan: AttemptPlan, *, status: str) -> None:
        self.closed = True
        self.cleanup_task = asyncio.create_task(
            self._cleanup_after_disconnect(plan, status=status)
        )
        with suppress(BaseException):
            await asyncio.shield(self.cleanup_task)

    async def _reserve(self, plan: AttemptPlan) -> None:
        await self._run_ledger(
            self.ledger.reserve,
            scope=self.scope,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            provider=plan.route.provider,
            model=plan.route.model,
            amount_micros=plan.reservation_micros,
            currency=self.currency,
            price_version=plan.price.version,
        )

    async def _release(self, plan: AttemptPlan) -> None:
        await self._run_ledger(
            self.ledger.release,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
        )

    async def _mark_unknown(
        self,
        plan: AttemptPlan,
        trace: dict[str, Any] | None = None,
    ) -> None:
        await self._run_ledger(
            self.ledger.mark_unknown,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            trace=trace,
        )

    async def _finish(self, plan: AttemptPlan, event: StreamEvent) -> None:
        self.final_plan = plan
        self.finish_reason = event.finish_reason
        self.usage_source = event.usage_source

        if event.usage_source == UsageSource.UNKNOWN:
            status = (
                TraceStatus.INCOMPLETE_UNKNOWN_USAGE
                if event.incomplete
                else TraceStatus.OK_UNKNOWN_USAGE
            )
            await self._mark_unknown(
                plan,
                trace=self._trace_kwargs(
                    plan, status, 0, incomplete=event.incomplete
                ),
            )
            self.closed = True
            return

        actual_micros = cost_micros(
            plan.price, event.prompt_tokens, event.completion_tokens
        )
        attempt = await self._run_ledger(
            self.ledger.settle,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            actual_micros=actual_micros,
            usage_source=event.usage_source,
            trace=self._trace_kwargs(
                plan,
                TraceStatus.OK_INCOMPLETE if event.incomplete else TraceStatus.OK,
                actual_micros,
                incomplete=event.incomplete,
            ),
        )
        self.actual_micros = actual_micros
        self.overage_micros = attempt.overage_micros
        self.closed = True

    async def _incomplete(self, plan: AttemptPlan, reason: str) -> None:
        if self.closed:
            return
        status = (
            TraceStatus.PROVIDER_ERROR
            if reason == "upstream_error"
            else TraceStatus.OK_INCOMPLETE
        )
        await self._mark_unknown(
            plan,
            trace=self._trace_kwargs(plan, status, 0, incomplete=True),
        )
        self.closed = True

    async def _cancel(self, plan: AttemptPlan) -> None:
        if self.closed:
            return
        await self._start_cleanup(plan, status=TraceStatus.CANCELLED)

    async def _cleanup_after_disconnect(
        self, plan: AttemptPlan, *, status: str = TraceStatus.CANCELLED
    ) -> None:
        # Wait for an already-started reserve/settle thread before marking
        # UNKNOWN, otherwise the cleanup can race the insert and leak RESERVED.
        await self._await_pending_ledger()
        with suppress(BaseException):
            await self._run_ledger(
                self.ledger.mark_unknown,
                request_id=self.request_id,
                attempt_no=plan.attempt_no,
                trace=self._trace_kwargs(plan, status, 0, incomplete=True),
            )
        self.closed = True

    def _trace_kwargs(
        self,
        plan: AttemptPlan,
        status: str,
        total_cost_micros: int,
        *,
        incomplete: bool,
    ) -> dict[str, Any]:
        return {
            "request_id": self.request_id,
            "session_id": _optional_str(self.request.metadata.get("session_id")),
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

    async def _trace(
        self,
        plan: AttemptPlan,
        status: str,
        total_cost_micros: int,
        *,
        incomplete: bool,
    ) -> None:
        await self._run_ledger(
            self.ledger.save_trace,
            **self._trace_kwargs(
                plan, status, total_cost_micros, incomplete=incomplete
            ),
        )

    # -- SSE ------------------------------------------------------------

    def _delta(self, event: StreamEvent) -> str:
        data: dict[str, Any] = {
            "request_id": self.request_id,
            "content": event.content,
        }
        if event.tool_call_delta:
            data["tool_calls"] = event.tool_call_delta
        return sse("delta", data)

    def _done(self, plan: AttemptPlan, event: StreamEvent) -> str:
        usage = None
        if event.usage_source == UsageSource.PROVIDER:
            usage = {
                "prompt_tokens": event.prompt_tokens,
                "completion_tokens": event.completion_tokens,
            }
        return sse(
            "done",
            {
                "request_id": self.request_id,
                "finish_reason": event.finish_reason,
                "incomplete": event.incomplete,
                "usage_source": event.usage_source,
                "usage": usage,
                "cost": as_float(self.actual_micros),
                "overage": as_float(self.overage_micros),
                "provider": plan.route.provider,
                "model": plan.route.model,
                "fallback_used": self.fallback_used,
            },
        )

    def _done_incomplete(self, reason: str) -> str:
        return sse(
            "done",
            {
                "request_id": self.request_id,
                "finish_reason": None,
                "incomplete": True,
                "usage_source": UsageSource.UNKNOWN,
                "usage": None,
                "cost": 0,
                "overage": 0,
                "fallback_used": self.fallback_used,
                "error": reason,
            },
        )

    def _error(self, code: str, message: str) -> str:
        return sse(
            "error",
            {
                "request_id": self.request_id,
                "code": code,
                "message": message,
            },
        )

    def _elapsed_ms(self) -> int:
        return int((time.perf_counter() - self.started) * 1000)


def _optional_str(value: object) -> str | None:
    return str(value) if value is not None else None
