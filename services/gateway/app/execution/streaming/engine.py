from __future__ import annotations

import asyncio
import time
from collections.abc import AsyncIterator
from typing import Any
from uuid import uuid4

from app.enums import Tier, TraceStatus, UsageSource
from app.execution.streaming.frames import StreamFrames
from app.execution.streaming.io import StreamIO
from app.ledger import Ledger
from app.providers import Provider, ProviderError, StreamEvent
from app.resilience import (
    LocalResilience,
    OutboundControlUnavailable,
    OutboundDenied,
    Permit,
    Resilience,
)
from app.routing.attempts import AttemptPlan, AttemptPlanner
from app.routing.pricing import cost_micros
from app.routing.router import ModelConfig
from app.schemas import ChatRequest
from app.telemetry import FIRST_TOKEN_LATENCY, PROVIDER_CALLS, STREAM_END, UPSTREAM_FIRST, tracer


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
        catalog: dict[str, ModelConfig],
        request: ChatRequest,
        task: str,
        scope: str,
        prompt_version: str,
        max_output_tokens: int,
        currency: str,
        force_tier: str | None = None,
        resilience: Resilience | None = None,
        started: float | None = None,
        profile: str = "rule",
    ) -> None:
        self.ledger = ledger
        self.planner = AttemptPlanner(
            providers, catalog, task, request.messages, max_output_tokens, profile
        )
        self.request = request
        self.task = task
        self.scope = scope
        self.prompt_version = prompt_version
        self.max_output_tokens = max_output_tokens
        self.currency = currency
        self.force_tier = force_tier if force_tier in (Tier.CHEAP, Tier.STRONG) else None
        self.resilience = resilience or LocalResilience()
        self.permit: Permit | None = None

        self.request_id = f"req_{uuid4().hex}"
        self.frames = StreamFrames(self.request_id)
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
        self.io = StreamIO()
        self.started = started if started is not None else time.perf_counter()
        self.first_token_observed = False

    @property
    def cleanup_task(self) -> asyncio.Task | None:
        return self.io.cleanup_task

    async def prepare(self) -> None:
        self.primary = self.planner.primary(self.force_tier)
        self.current = self.primary
        self.route_reason = self.primary.route.reason
        try:
            await self._reserve_and_acquire(self.primary)
        except OutboundDenied as denied:
            if denied.code != "provider_circuit_open":
                raise
            fallback = self.planner.fallback(self.primary)
            self.current = fallback
            self.fallback_used = True
            self.route_reason = f"{self.primary.route.reason}; fallback={fallback.route.reason}"
            await self._reserve_and_acquire(fallback)

    async def events(self) -> AsyncIterator[str]:
        assert self.current is not None
        plan = self.current
        try:
            while True:
                plan = self.current
                assert plan is not None
                try:
                    outbound = time.perf_counter()
                    async for event in self._provider_stream(plan):
                        if event.kind == "delta":
                            if event.visible:
                                self.state = "COMMITTED"
                                if not self.first_token_observed:
                                    FIRST_TOKEN_LATENCY.labels(
                                        plan.route.provider, plan.route.model
                                    ).observe(time.perf_counter() - self.started)
                                    UPSTREAM_FIRST.labels(plan.route.provider).observe(
                                        time.perf_counter() - outbound
                                    )
                                    self.first_token_observed = True
                            yield self.frames.delta(event)
                        elif event.kind == "done":
                            await self._finish(plan, event)
                            PROVIDER_CALLS.labels(
                                plan.route.provider,
                                plan.route.model,
                                "incomplete" if event.incomplete else "ok",
                            ).inc()
                            await self._finish_permit(not event.incomplete)
                            if not self.terminal_sent:
                                self.terminal_sent = True
                                yield self.frames.done(
                                    plan,
                                    event,
                                    actual_micros=self.actual_micros,
                                    overage_micros=self.overage_micros,
                                    fallback_used=self.fallback_used,
                                )
                            return

                    # Provider ended without a terminal done event.
                    await self._finish_permit(False)
                    await self._incomplete(plan, "missing_done")
                    if not self.terminal_sent:
                        self.terminal_sent = True
                        yield self.frames.error(
                            "missing_done", "upstream stream ended without done"
                        )
                        yield self.frames.done_incomplete("missing_done", self.fallback_used)
                    return
                except ProviderError as exc:
                    PROVIDER_CALLS.labels(
                        plan.route.provider, plan.route.model, "provider_error"
                    ).inc()
                    await self._finish_permit(exc.breaker_result)
                    if self.state == "PRE_CONTENT" and not self.fallback_used:
                        self.fallback_used = True
                        await self._release(plan)
                        fallback = self.planner.fallback(self.primary)
                        self.current = fallback
                        self.route_reason = (
                            f"{self.primary.route.reason}; fallback={fallback.route.reason}"
                        )
                        try:
                            await self._reserve_and_acquire(fallback)
                        except Exception as reserve_exc:
                            if isinstance(reserve_exc, OutboundControlUnavailable):
                                reason = "outbound_control_unavailable"
                            else:
                                reason = "fallback_unavailable"
                            await self._trace(fallback, "fallback_unavailable", 0, incomplete=True)
                            self.closed = True
                            if not self.terminal_sent:
                                self.terminal_sent = True
                                yield self.frames.error(reason, reason)
                                yield self.frames.done_incomplete(
                                    "fallback_unavailable", self.fallback_used
                                )
                            return
                        continue

                    await self._incomplete(plan, "upstream_error")
                    if not self.terminal_sent:
                        self.terminal_sent = True
                        yield self.frames.error("upstream_error", str(exc))
                        yield self.frames.done_incomplete("upstream_error", self.fallback_used)
                    return
                except (asyncio.CancelledError, GeneratorExit):
                    await self._finish_permit(None)
                    await self._cancel(plan)
                    raise
        except Exception as exc:
            # Adapter or ledger raised something unexpected. Keep the stream
            # contract: cleanup once, then exactly one error + done pair.
            target = self.current or plan
            await self._finish_permit(None)
            if not self.closed:
                await self._start_cleanup(target, status=TraceStatus.INTERNAL_ERROR)
            if not self.terminal_sent:
                self.terminal_sent = True
                yield self.frames.error(TraceStatus.INTERNAL_ERROR, str(exc))
                yield self.frames.done_incomplete(TraceStatus.INTERNAL_ERROR, self.fallback_used)
        finally:
            STREAM_END.labels(
                "cancel"
                if not self.terminal_sent
                else "visible"
                if self.first_token_observed
                else "empty"
            ).inc()
            if not self.closed:
                await self._start_cleanup(self.current or plan, status=TraceStatus.CANCELLED)

    # -- ledger ---------------------------------------------------------

    async def _provider_stream(self, plan: AttemptPlan) -> AsyncIterator[StreamEvent]:
        # The consumer can close the iterator in a different task after a yield.
        # Inherit the parent without attaching a context token across frames.
        with tracer().start_span(
            "gateway.provider.stream",
            attributes={
                "provider.name": plan.route.provider,
                "provider.model": plan.route.model,
                "provider.attempt": plan.attempt_no,
            },
        ):
            async for event in plan.provider.stream(
                self.request.messages, plan.route.model, max_tokens=self.max_output_tokens
            ):
                yield event

    async def _reserve(self, plan: AttemptPlan) -> None:
        await self.io.run(
            self.ledger.reserve,
            **plan.reservation(self.scope, self.request_id, self.currency),
        )

    async def _reserve_and_acquire(self, plan: AttemptPlan) -> None:
        await self._reserve(plan)
        workload = "evaluation" if self.scope.startswith("eval_") else "interactive"
        try:
            self.permit = await self.resilience.acquire(
                self.task, plan.route.provider, plan.route.model, workload=workload
            )
        except OutboundDenied:
            await self.io.run(
                self.ledger.release,
                request_id=self.request_id,
                attempt_no=plan.attempt_no,
                trace=self._trace_kwargs(plan, "provider_rejected", 0, incomplete=True),
            )
            raise
        except Exception as unavailable:
            await self.io.run(
                self.ledger.release,
                request_id=self.request_id,
                attempt_no=plan.attempt_no,
                trace=self._trace_kwargs(plan, "outbound_control_unavailable", 0, incomplete=True),
            )
            raise OutboundControlUnavailable from unavailable

    async def _finish_permit(self, success: bool | None) -> None:
        permit, self.permit = self.permit, None
        if permit is None:
            return
        try:
            await permit.finish(success)
        except Exception:
            # Provider usage must still be settled when Redis is unavailable.
            pass

    async def _release(self, plan: AttemptPlan) -> None:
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
                trace=self._trace_kwargs(plan, status, 0, incomplete=event.incomplete),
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
            TraceStatus.PROVIDER_ERROR if reason == "upstream_error" else TraceStatus.OK_INCOMPLETE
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

    async def _start_cleanup(self, plan: AttemptPlan, *, status: str) -> None:
        self.closed = True
        await self.io.cleanup(
            self.ledger.mark_unknown,
            request_id=self.request_id,
            attempt_no=plan.attempt_no,
            trace=self._trace_kwargs(plan, status, 0, incomplete=True),
        )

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
        await self.io.run(
            self.ledger.save_trace,
            **self._trace_kwargs(plan, status, total_cost_micros, incomplete=incomplete),
        )

    def _elapsed_ms(self) -> int:
        return int((time.perf_counter() - self.started) * 1000)


def _optional_str(value: object) -> str | None:
    return str(value) if value is not None else None
