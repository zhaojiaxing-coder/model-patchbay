from __future__ import annotations

import asyncio
import logging
import os
import time
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException
from fastapi.responses import JSONResponse, StreamingResponse
from opentelemetry.propagate import extract
from starlette.concurrency import run_in_threadpool

from app.admission.checks import admit
from app.config import settings
from app.enums import Tier
from app.execution.completion import AdapterError, Completion, InProgress, ReconciliationRequired
from app.execution.streaming.engine import StreamingChat
from app.ledger import (
    CurrencyMismatch,
    InsufficientBudget,
    Ledger,
    LedgerError,
)
from app.ledger.money import to_micros
from app.providers import FakeProvider, OpenAICompatibleProvider, Provider, ProviderError
from app.resilience import (
    LocalResilience,
    OutboundControlUnavailable,
    OutboundDenied,
    RedisResilience,
    Resilience,
)
from app.routing.attempts import AttemptPlanner
from app.routing.router import PROFILES, build_catalog
from app.schemas import (
    BalanceResponse,
    ChatRequest,
    ChatResponse,
    TraceResponse,
)
from app.telemetry import HTTP_DURATION, HTTP_REQUESTS, metrics_app, tracer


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
    resilience: Resilience | None = None,
    *,
    eval_mode: bool = False,
) -> FastAPI:
    owns_ledger = ledger is None
    ledger = ledger or Ledger(settings.database_url)
    providers = providers or build_providers()
    owns_resilience = resilience is None
    redis_url = os.getenv("OUTBOUND_REDIS_URL")
    resilience = resilience or (
        RedisResilience.from_url(redis_url) if redis_url else LocalResilience()
    )
    catalog = build_catalog()
    default_profile = os.getenv("ROUTING_PROFILE", "rule")
    if default_profile not in PROFILES:
        raise ValueError("unsupported ROUTING_PROFILE")

    async def startup() -> None:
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
        await run_in_threadpool(ledger.recover_unstarted_claims)
        await run_in_threadpool(ledger.recover_orphans)

    async def maintain() -> None:
        while True:
            try:
                await run_in_threadpool(ledger.recover_orphans)
                await run_in_threadpool(ledger.collect_totals)
            except Exception as exc:
                logging.getLogger(__name__).warning("Ledger maintenance: %s", type(exc).__name__)
            await asyncio.sleep(15)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        try:
            await startup()
            task = asyncio.create_task(maintain())
            try:
                yield
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        finally:
            if owns_ledger:
                await run_in_threadpool(ledger.close)
            if owns_resilience:
                await resilience.close()

    app = FastAPI(title="Model Patchbay Gateway", version="0.1.0", lifespan=lifespan)
    app.state.ledger = ledger
    app.state.providers = providers
    app.state.catalog = catalog
    app.state.eval_mode = eval_mode
    app.state.resilience = resilience

    @app.middleware("http")
    async def observe_http(request, call_next):
        path = request.url.path
        if path == "/v1/chat/completions":
            route_name = "chat_completions"
        elif path.startswith("/v1/traces/"):
            route_name = "trace_lookup"
        elif path == "/v1/balance":
            route_name = "balance"
        else:
            route_name = "other"
        started = time.perf_counter()
        with tracer().start_as_current_span(
            "gateway.http", context=extract(request.headers), attributes={"http.route": route_name}
        ) as span:
            try:
                response = await call_next(request)
            except Exception:
                HTTP_REQUESTS.labels(route_name, "500").inc()
                HTTP_DURATION.labels(route_name).observe(time.perf_counter() - started)
                span.set_attribute("http.response.status_code", 500)
                raise
            status = str(response.status_code)
            span.set_attribute("http.response.status_code", response.status_code)
            HTTP_REQUESTS.labels(route_name, status).inc()
            HTTP_DURATION.labels(route_name).observe(time.perf_counter() - started)
            return response

    app.mount("/metrics", metrics_app())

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
    async def chat_completions(
        request: ChatRequest,
    ) -> ChatResponse | JSONResponse | StreamingResponse:
        started = time.perf_counter()
        profile = request.metadata.get("route_profile", "rule") if eval_mode else default_profile
        if profile not in PROFILES:
            raise HTTPException(status_code=400, detail="invalid route profile")
        options = await admit(request, app.state.ledger, eval_mode=app.state.eval_mode)
        try:
            if request.stream:
                chat = StreamingChat(
                    started=started,
                    profile=profile,
                    ledger=app.state.ledger,
                    providers=app.state.providers,
                    catalog=app.state.catalog,
                    request=request,
                    task=options.task,
                    scope=options.scope,
                    prompt_version=options.prompt_version,
                    max_output_tokens=options.max_output_tokens,
                    currency=settings.currency,
                    force_tier=options.force_tier,
                    resilience=app.state.resilience,
                )
                await chat.prepare()
                return StreamingResponse(
                    chat.events(),
                    media_type="text/event-stream",
                    headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
                )

            planner = AttemptPlanner(
                app.state.providers,
                app.state.catalog,
                options.task,
                request.messages,
                options.max_output_tokens, profile,
            )
            result = await Completion(app.state.ledger, planner, options, settings.currency,
                                      resilience=app.state.resilience).run()
            # Return a stored JSON snapshot verbatim, including older response versions.
            return JSONResponse(content=result) if isinstance(result, dict) else result
        except ReconciliationRequired as exc:
            raise HTTPException(
                status_code=409,
                detail="reconciliation_required",
                headers={"X-Request-ID": str(exc)},
            ) from exc
        except InProgress as exc:
            raise HTTPException(status_code=409, detail="duplicate request in progress") from exc
        except InsufficientBudget as exc:
            raise HTTPException(status_code=402, detail=str(exc)) from exc
        except OutboundDenied as exc:
            if exc.code == "provider_rate_limited":
                seconds = max(1, (exc.retry_after_ms + 999) // 1000)
                return JSONResponse(status_code=429,
                    content={"detail": exc.code, "retry_after_ms": exc.retry_after_ms},
                    headers={"Retry-After": str(seconds)})
            seconds = max(1, (exc.retry_after_ms + 999) // 1000)
            raise HTTPException(status_code=503, detail=exc.code,
                                headers={"Retry-After": str(seconds)}) from exc
        except OutboundControlUnavailable as exc:
            raise HTTPException(status_code=503, detail="outbound_control_unavailable") from exc
        except CurrencyMismatch as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except LedgerError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        except ProviderError as exc:
            raise HTTPException(status_code=502, detail=str(exc)) from exc
        except AdapterError as exc:
            raise HTTPException(status_code=500, detail="upstream adapter error") from exc

    return app
