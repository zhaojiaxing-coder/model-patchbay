from __future__ import annotations

import os
import time
from contextlib import asynccontextmanager
from uuid import uuid4

from fastapi import FastAPI, HTTPException
from starlette.concurrency import run_in_threadpool

from .config import settings
from .ledger import InsufficientBudget, Ledger, LedgerError
from .money import as_float, to_micros
from .pricing import cost_micros, estimate_prompt_tokens, max_cost_micros, price_for
from .providers import FakeProvider, OpenAICompatibleProvider, Provider, ProviderError
from .router import build_catalog, route
from .schemas import (
    BalanceResponse,
    ChatMessage,
    ChatRequest,
    ChatResponse,
    Choice,
    TraceResponse,
    Usage,
)


def build_providers() -> dict[str, Provider]:
    providers: dict[str, Provider] = {}

    cheap_base = os.getenv("GATEWAY_CHEAP_BASE_URL")
    cheap_key = os.getenv("GATEWAY_CHEAP_API_KEY")
    if cheap_base and cheap_key:
        providers["cheap"] = OpenAICompatibleProvider("cheap", cheap_base, cheap_key)
    else:
        providers["cheap"] = FakeProvider("cheap")

    strong_base = os.getenv("GATEWAY_STRONG_BASE_URL")
    strong_key = os.getenv("GATEWAY_STRONG_API_KEY")
    if strong_base and strong_key:
        providers["strong"] = OpenAICompatibleProvider("strong", strong_base, strong_key)
    else:
        providers["strong"] = FakeProvider("strong")

    return providers


def create_app(
    ledger: Ledger | None = None,
    providers: dict[str, Provider] | None = None,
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
        yield

    app = FastAPI(title="Model Patchbay Gateway", version="0.1.0", lifespan=lifespan)
    app.state.ledger = ledger
    app.state.providers = providers
    app.state.catalog = catalog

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
    async def chat_completions(request: ChatRequest) -> ChatResponse:
        if request.stream:
            raise HTTPException(
                status_code=400,
                detail="streaming is planned for M2; send stream=false",
            )

        task = str(request.metadata.get("task", "faq_answer"))
        scope = str(request.metadata.get("scope", settings.default_scope))
        max_output_tokens = int(request.metadata.get("max_output_tokens", 512))
        prompt_version = str(
            request.metadata.get("prompt_version", settings.default_prompt_version)
        )

        request_id = f"req_{uuid4().hex}"
        chosen = route(task, app.state.catalog)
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
            raise HTTPException(status_code=402, detail=str(exc)) from exc
        except LedgerError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

        started = time.perf_counter()
        try:
            result = await provider.chat(request.messages, chosen.model)
        except ProviderError as exc:
            await run_in_threadpool(
                app.state.ledger.release, request_id=request_id, attempt_no=1
            )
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
                status="provider_error",
                total_cost_micros=0,
                currency=settings.currency,
                latency_ms=latency_ms,
            )
            raise HTTPException(status_code=502, detail=str(exc)) from exc

        actual_micros = cost_micros(
            price, result.prompt_tokens, result.completion_tokens
        )
        await run_in_threadpool(
            app.state.ledger.settle,
            request_id=request_id,
            attempt_no=1,
            actual_micros=actual_micros,
            usage_source="provider",
        )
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
            status="ok",
            total_cost_micros=actual_micros,
            currency=settings.currency,
            latency_ms=latency_ms,
        )

        return ChatResponse(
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
                "latency_ms": latency_ms,
            },
        )

    return app


def _optional_str(value: object) -> str | None:
    return str(value) if value is not None else None


app = create_app()
