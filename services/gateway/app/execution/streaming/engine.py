from __future__ import annotations

import asyncio
import time
from collections.abc import AsyncIterator, Iterator
from uuid import uuid4

from app.enums import StreamEventKind, Tier, TraceStatus
from app.execution.outbound import reserve_and_acquire
from app.execution.streaming.frames import StreamFrames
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
from app.routing.router import ModelConfig
from app.schemas import ChatRequest
from app.telemetry import FIRST_TOKEN_LATENCY, PROVIDER_CALLS, STREAM_END, UPSTREAM_FIRST, tracer

from .accounting import StreamAccounting
from .lifecycle import StreamLifecycle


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
        self.max_output_tokens = max_output_tokens
        self.currency = currency
        self.force_tier = force_tier if force_tier in (Tier.CHEAP, Tier.STRONG) else None
        self.resilience = resilience or LocalResilience()
        self.permit: Permit | None = None

        self.request_id = f"req_{uuid4().hex}"
        self.frames = StreamFrames(self.request_id)
        self.lifecycle = StreamLifecycle()
        self.current: AttemptPlan | None = None
        self.started = started if started is not None else time.perf_counter()
        self.accounting = StreamAccounting(
            ledger,
            self.request_id,
            _optional_str(request.metadata.get("session_id")),
            task,
            currency,
            prompt_version,
            self.started,
        )

    @property
    def cleanup_task(self) -> asyncio.Task | None:
        return self.accounting.io.cleanup_task

    async def prepare(self) -> None:
        primary = self.planner.primary(self.force_tier)
        self.current = primary
        self.accounting.route_reason = primary.route.reason
        try:
            await self._reserve_and_acquire(primary)
        except OutboundDenied as denied:
            if denied.code != TraceStatus.CIRCUIT_OPEN or not self.lifecycle.start_fallback():
                raise
            await self._reserve_and_acquire(self._select_fallback(primary))

    def _select_fallback(self, primary: AttemptPlan) -> AttemptPlan:
        fallback = self.planner.fallback(primary)
        self.current = fallback
        self.accounting.route_reason = f"{primary.route.reason}; fallback={fallback.route.reason}"
        return fallback

    def _failure_frames(
        self, code: TraceStatus, message: str, *, done_reason: TraceStatus | None = None
    ) -> Iterator[str]:
        if self.lifecycle.take_terminal():
            yield self.frames.error(code, message)
            yield self.frames.done_incomplete(done_reason or code, self.lifecycle.fallback_used)

    async def events(self) -> AsyncIterator[str]:
        plan = self.current
        assert plan is not None
        try:
            while True:
                try:
                    outbound = time.perf_counter()
                    async for event in self._provider_stream(plan):
                        if event.kind == StreamEventKind.DELTA:
                            if self.lifecycle.observe_delta(event.visible):
                                FIRST_TOKEN_LATENCY.labels(
                                    plan.route.provider, plan.route.model
                                ).observe(time.perf_counter() - self.started)
                                UPSTREAM_FIRST.labels(plan.route.provider).observe(
                                    time.perf_counter() - outbound
                                )
                            yield self.frames.delta(event)
                        elif event.kind == StreamEventKind.DONE:
                            await self.accounting.finish(plan, event)
                            PROVIDER_CALLS.labels(
                                plan.route.provider,
                                plan.route.model,
                                "incomplete" if event.incomplete else "ok",
                            ).inc()
                            await self._finish_permit(not event.incomplete)
                            if self.lifecycle.take_terminal():
                                yield self.frames.done(
                                    plan,
                                    event,
                                    actual_micros=self.accounting.actual_micros,
                                    overage_micros=self.accounting.overage_micros,
                                    fallback_used=self.lifecycle.fallback_used,
                                )
                            return

                    # Provider ended without a terminal done event.
                    await self._finish_permit(False)
                    await self.accounting.incomplete(plan, TraceStatus.MISSING_DONE)
                    for frame in self._failure_frames(
                        TraceStatus.MISSING_DONE, "upstream stream ended without done"
                    ):
                        yield frame
                    return
                except ProviderError as exc:
                    PROVIDER_CALLS.labels(
                        plan.route.provider, plan.route.model, TraceStatus.PROVIDER_ERROR
                    ).inc()
                    await self._finish_permit(exc.breaker_result)
                    if self.lifecycle.start_fallback():
                        await self.accounting.release(plan)
                        plan = self._select_fallback(plan)
                        try:
                            await self._reserve_and_acquire(plan)
                        except Exception as reserve_exc:
                            reason = (
                                TraceStatus.CONTROL_UNAVAILABLE
                                if isinstance(reserve_exc, OutboundControlUnavailable)
                                else TraceStatus.FALLBACK_UNAVAILABLE
                            )
                            await self.accounting.fallback_unavailable(plan)
                            for frame in self._failure_frames(
                                reason, reason, done_reason=TraceStatus.FALLBACK_UNAVAILABLE
                            ):
                                yield frame
                            return
                        continue

                    await self.accounting.incomplete(plan, TraceStatus.UPSTREAM_ERROR)
                    for frame in self._failure_frames(TraceStatus.UPSTREAM_ERROR, str(exc)):
                        yield frame
                    return
                except (asyncio.CancelledError, GeneratorExit):
                    await self._finish_permit(None)
                    await self.accounting.cleanup(plan, status=TraceStatus.CANCELLED)
                    raise
        except Exception as exc:
            # Adapter or ledger raised something unexpected. Keep the stream
            # contract: cleanup once, then exactly one error + done pair.
            await self._finish_permit(None)
            await self.accounting.cleanup(plan, status=TraceStatus.INTERNAL_ERROR)
            for frame in self._failure_frames(TraceStatus.INTERNAL_ERROR, str(exc)):
                yield frame
        finally:
            STREAM_END.labels(self.lifecycle.end_label).inc()
            await self.accounting.cleanup(plan, status=TraceStatus.CANCELLED)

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

    async def _reserve_and_acquire(self, plan: AttemptPlan) -> None:
        self.permit = await reserve_and_acquire(
            plan,
            ledger=self.ledger,
            run=self.accounting.io.run,
            resilience=self.resilience,
            task=self.task,
            scope=self.scope,
            request_id=self.request_id,
            currency=self.currency,
            rejection_trace=lambda code: self.accounting.trace(plan, code, 0),
            denial_status=TraceStatus.PROVIDER_REJECTED,
        )

    async def _finish_permit(self, success: bool | None) -> None:
        permit, self.permit = self.permit, None
        if permit is None:
            return
        try:
            await permit.finish(success)
        except Exception:
            # Provider usage must still be settled when Redis is unavailable.
            pass


def _optional_str(value: object) -> str | None:
    return str(value) if value is not None else None
