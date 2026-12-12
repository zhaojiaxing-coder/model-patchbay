from __future__ import annotations

import logging
import os
import time
from contextlib import asynccontextmanager
from uuid import uuid4

from fastapi import FastAPI, HTTPException
from fastapi.responses import JSONResponse, StreamingResponse
from psycopg import Error as DatabaseError
from starlette.concurrency import run_in_threadpool

from .config import settings
from .enums import AttemptStatus, Task, Tier, TraceStatus, UsageSource
from .guardrails import contains_payment_card
from .ledger import (
    CurrencyMismatch,
    InsufficientBudget,
    Ledger,
    LedgerError,
)
from .money import as_float, to_micros
from .pricing import cost_micros, estimate_prompt_tokens, max_cost_micros, price_for
from .providers import FakeProvider, OpenAICompatibleProvider, Provider, ProviderError
from .router import build_catalog, force_route, route
from .schemas import (
    BalanceResponse,
    ChatMessage,
    ChatRequest,
    ChatResponse,
    Choice,
    TraceResponse,
    Usage,
)
from .streaming import StreamingChat


def build_providers() -> dict[str, Provider]:
    providers: dict[str, Provider] = {}

    cheap_base = os.getenv("GATEWAY_CHEAP_BASE_URL")
    cheap_key = os.getenv("GATEWAY_CHEAP_API_KEY")
    if cheap_base and cheap_key:
        providers[Tier.CHEAP] = OpenAICompatibleProvider(Tier.CHEAP, cheap_base, cheap_key)
    else:
        providers[Tier.CHEAP] = FakeProvider(Tier.CHEAP)

    strong_base = os.getenv("GATEWAY_STRONG_BASE_URL")
    strong_key = os.getenv("GATEWAY_STRONG_API_KEY")
    if strong_base and strong_key:
        providers[Tier.STRONG] = OpenAICompatibleProvider(Tier.STRONG, strong_base, strong_key)
    else:
        providers[Tier.STRONG] = FakeProvider(Tier.STRONG)

    return providers


def create_app(
    ledger: Ledger | None = None,
    providers: dict[str, Provider] | None = None,
    *,
    eval_mode: bool = False,
) -> FastAPI:
    ledger = ledger or Ledger(settings.database_url)
    providers = providers or build_providers()
    catalog = build_catalog()

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        await run_in_threadpool(
            ledger.ensure_budget,
            settings.default_scope,
            to_micros(settings.default_budget),
            settings.currency,
        )
        await run_in_threadpool(
            ledger.ensure_budget,
            settings.business_scope,
            to_micros(settings.business_budget),
            settings.currency,
        )
        # A crash can leave attempts RESERVED. Move them to UNKNOWN so the
        # reservation is visible to reconciliation instead of leaking forever.
        open_attempts = await run_in_threadpool(ledger.recover_open_attempts)
        for attempt in open_attempts:
            if attempt.status == AttemptStatus.RESERVED:
                await run_in_threadpool(
                    ledger.mark_unknown,
                    request_id=attempt.request_id,
                    attempt_no=attempt.attempt_no,
                )
        yield

    app = FastAPI(title="Model Patchbay Gateway", version="0.1.0", lifespan=lifespan)
    app.state.ledger = ledger
    app.state.providers = providers
    app.state.catalog = catalog
    app.state.eval_mode = eval_mode

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok"}

    @app.get("/v1/balance", response_model=BalanceResponse)
    async def balance(scope: str = settings.default_scope) -> BalanceResponse:
        try:
            data = await run_in_threadpool(app.state.ledger.balance, scope)
        except LedgerError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        return BalanceResponse(**data)

    @app.get("/v1/traces/{request_id}", response_model=TraceResponse)
    async def get_trace(request_id: str) -> TraceResponse:
        trace = await run_in_threadpool(app.state.ledger.get_trace, request_id)
        if trace is None:
            raise HTTPException(status_code=404, detail="trace not found")
        return TraceResponse(**trace)

    @app.post("/v1/chat/completions", response_model=ChatResponse)
    async def chat_completions(request: ChatRequest):
        task = str(request.metadata.get("task", Task.FAQ_ANSWER))
        scope = str(request.metadata.get("scope", settings.default_scope))
        prompt_version = str(
            request.metadata.get("prompt_version", settings.default_prompt_version)
        )
        idempotency_key = _optional_str(request.metadata.get("idempotency_key"))
        force_tier = _optional_str(request.metadata.get("force_tier"))
        if not app.state.eval_mode or force_tier not in (Tier.CHEAP, Tier.STRONG):
            force_tier = None

        try:
            max_output_tokens = int(request.metadata.get("max_output_tokens", 512))
        except (TypeError, ValueError) as exc:
            raise HTTPException(status_code=400, detail="invalid max_output_tokens") from exc
        if not 1 <= max_output_tokens <= 4096:
            raise HTTPException(
                status_code=400,
                detail="max_output_tokens must be between 1 and 4096",
            )

        if request.stream and idempotency_key is not None:
            raise HTTPException(
                status_code=400,
                detail="idempotency_key is not supported for streaming yet",
            )

        if not await run_in_threadpool(app.state.ledger.scope_exists, scope):
            raise HTTPException(status_code=404, detail=f"budget scope not found: {scope}")

        checked_at = time.perf_counter()
        if await run_in_threadpool(contains_payment_card, request.messages):
            request_id = f"req_{uuid4().hex}"
            status = TraceStatus.GUARDRAIL_PAYMENT_CARD
            headers = {}
            try:
                await run_in_threadpool(
                    app.state.ledger.save_trace,
                    request_id=request_id,
                    session_id=_trace_text(request.metadata.get("session_id")),
                    task=_trace_text(task),
                    route_reason=status,
                    provider=None,
                    model=None,
                    prompt_version=_trace_text(prompt_version),
                    status=status,
                    total_cost_micros=0,
                    currency=settings.currency,
                    latency_ms=int((time.perf_counter() - checked_at) * 1000),
                )
                headers["X-Request-ID"] = request_id
            except (DatabaseError, UnicodeError) as exc:
                # The rejection does not depend on audit storage being available.
                logging.getLogger(__name__).error(
                    "guardrail trace write failed request_id=%s error_type=%s",
                    request_id,
                    type(exc).__name__,
                )
            raise HTTPException(status_code=422, detail=status, headers=headers)

        if request.stream:
            chat = StreamingChat(
                ledger=app.state.ledger,
                providers=app.state.providers,
                catalog=app.state.catalog,
                request=request,
                task=task,
                scope=scope,
                prompt_version=prompt_version,
                max_output_tokens=max_output_tokens,
                currency=settings.currency,
                force_tier=force_tier,
            )
            try:
                await chat.prepare()
            except InsufficientBudget as exc:
                raise HTTPException(status_code=402, detail=str(exc)) from exc
            except CurrencyMismatch as exc:
                raise HTTPException(status_code=400, detail=str(exc)) from exc
            except LedgerError as exc:
                raise HTTPException(status_code=500, detail=str(exc)) from exc
            return StreamingResponse(
                chat.events(),
                media_type="text/event-stream",
                headers={
                    "Cache-Control": "no-cache",
                    "X-Accel-Buffering": "no",
                },
            )

        request_id = f"req_{uuid4().hex}"

        if idempotency_key is not None:
            claimed, existing = await run_in_threadpool(
                app.state.ledger.claim_idempotency,
                scope=scope,
                idempotency_key=idempotency_key,
                request_id=request_id,
            )
            if not claimed:
                if existing and existing.get("status") == "completed":
                    return JSONResponse(content=existing["response_json"], status_code=200)
                return JSONResponse(
                    content={"detail": "duplicate request in progress"},
                    status_code=409,
                )

        async def fail_idempotency() -> None:
            if idempotency_key is not None:
                await run_in_threadpool(
                    app.state.ledger.fail_idempotency,
                    scope=scope,
                    idempotency_key=idempotency_key,
                )

        chosen = (
            force_route(task, force_tier, app.state.catalog)
            if force_tier is not None
            else route(task, app.state.catalog)
        )
        provider = app.state.providers[chosen.provider]
        price = price_for(chosen.provider, chosen.model)
        prompt_tokens_estimate = estimate_prompt_tokens(request.messages)
        reservation_micros = max_cost_micros(
            price, prompt_tokens_estimate, max_output_tokens
        )

        try:
            await run_in_threadpool(
                app.state.ledger.reserve,
                scope=scope,
                request_id=request_id,
                attempt_no=1,
                provider=chosen.provider,
                model=chosen.model,
                amount_micros=reservation_micros,
                currency=settings.currency,
                price_version=price.version,
            )
        except InsufficientBudget as exc:
            await fail_idempotency()
            raise HTTPException(status_code=402, detail=str(exc)) from exc
        except CurrencyMismatch as exc:
            await fail_idempotency()
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except LedgerError as exc:
            await fail_idempotency()
            raise HTTPException(status_code=500, detail=str(exc)) from exc

        started = time.perf_counter()

        async def trace_failure(status: str) -> None:
            latency_ms = int((time.perf_counter() - started) * 1000)
            await run_in_threadpool(
                app.state.ledger.save_trace,
                request_id=request_id,
                session_id=_optional_str(request.metadata.get("session_id")),
                task=task,
                route_reason=chosen.reason,
                provider=chosen.provider,
                model=chosen.model,
                prompt_version=prompt_version,
                status=status,
                total_cost_micros=0,
                currency=settings.currency,
                latency_ms=latency_ms,
            )

        try:
            result = await provider.chat(
                request.messages,
                chosen.model,
                max_tokens=max_output_tokens,
            )
        except ProviderError as exc:
            await run_in_threadpool(
                app.state.ledger.release, request_id=request_id, attempt_no=1
            )
            await trace_failure(TraceStatus.PROVIDER_ERROR)
            await fail_idempotency()
            raise HTTPException(status_code=502, detail=str(exc)) from exc
        except Exception as exc:
            # Unexpected adapter/parsing failure: release so the reservation
            # does not leak, and expose a stable error to the caller.
            await run_in_threadpool(
                app.state.ledger.release, request_id=request_id, attempt_no=1
            )
            await trace_failure(TraceStatus.INTERNAL_ERROR)
            await fail_idempotency()
            raise HTTPException(status_code=500, detail="upstream adapter error") from exc

        latency_ms = int((time.perf_counter() - started) * 1000)
        usage_source = result.usage_source
        overage_micros = 0

        if usage_source == UsageSource.UNKNOWN:
            # The provider returned no trustworthy usage. Keep the reservation
            # for reconciliation instead of recording a zero-cost call.
            await run_in_threadpool(
                app.state.ledger.mark_unknown,
                request_id=request_id,
                attempt_no=1,
            )
            await run_in_threadpool(
                app.state.ledger.save_trace,
                request_id=request_id,
                session_id=_optional_str(request.metadata.get("session_id")),
                task=task,
                route_reason=chosen.reason,
                provider=chosen.provider,
                model=chosen.model,
                prompt_version=prompt_version,
                status=TraceStatus.OK_UNKNOWN_USAGE,
                total_cost_micros=0,
                currency=settings.currency,
                latency_ms=latency_ms,
            )
            actual_micros = 0
        else:
            actual_micros = cost_micros(
                price, result.prompt_tokens, result.completion_tokens
            )
            attempt = await run_in_threadpool(
                app.state.ledger.settle,
                request_id=request_id,
                attempt_no=1,
                actual_micros=actual_micros,
                usage_source=usage_source,
                trace={
                    "session_id": _optional_str(request.metadata.get("session_id")),
                    "task": task,
                    "route_reason": chosen.reason,
                    "provider": chosen.provider,
                    "model": chosen.model,
                    "prompt_version": prompt_version,
                    "status": TraceStatus.OK,
                    "total_cost_micros": actual_micros,
                    "currency": settings.currency,
                    "latency_ms": latency_ms,
                },
            )
            overage_micros = attempt.overage_micros

        response = ChatResponse(
            id=request_id,
            created=int(time.time()),
            model=result.model,
            choices=[
                Choice(
                    message=ChatMessage(role="assistant", content=result.content),
                )
            ],
            usage=Usage(
                prompt_tokens=result.prompt_tokens,
                completion_tokens=result.completion_tokens,
                total_tokens=result.prompt_tokens + result.completion_tokens,
            ),
            metadata={
                "request_id": request_id,
                "provider": chosen.provider,
                "route_reason": chosen.reason,
                "prompt_version": prompt_version,
                "cost": as_float(actual_micros),
                "currency": settings.currency,
                "reserved": as_float(reservation_micros),
                "overage": as_float(overage_micros),
                "usage_source": usage_source,
                "latency_ms": latency_ms,
            },
        )

        if idempotency_key is not None:
            await run_in_threadpool(
                app.state.ledger.complete_idempotency,
                scope=scope,
                idempotency_key=idempotency_key,
                response_json=response.model_dump(mode="json"),
            )

        return response

    return app


def _optional_str(value: object) -> str | None:
    return str(value) if value is not None else None


def _trace_text(value: object, *, max_length: int = 256) -> str | None:
    if value is None:
        return None
    text = str(value).replace("\x00", "\ufffd")
    if contains_payment_card([ChatMessage(role="user", content=text)]):
        return None
    return text[:max_length]
