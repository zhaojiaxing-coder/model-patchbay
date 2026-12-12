from __future__ import annotations

import os
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException
from fastapi.responses import JSONResponse, StreamingResponse
from starlette.concurrency import run_in_threadpool

from app.admission.checks import admit
from app.config import settings
from app.enums import AttemptStatus, Tier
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
from app.routing.attempts import AttemptPlanner
from app.routing.router import build_catalog
from app.schemas import (
    BalanceResponse,
    ChatRequest,
    ChatResponse,
    TraceResponse,
)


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
        await run_in_threadpool(ledger.recover_unstarted_claims)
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
    async def chat_completions(
        request: ChatRequest,
    ) -> ChatResponse | JSONResponse | StreamingResponse:
        options = await admit(request, app.state.ledger, eval_mode=app.state.eval_mode)
        try:
            if request.stream:
                chat = StreamingChat(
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
                options.max_output_tokens,
            )
            result = await Completion(app.state.ledger, planner, options, settings.currency).run()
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
        except CurrencyMismatch as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except LedgerError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        except ProviderError as exc:
            raise HTTPException(status_code=502, detail=str(exc)) from exc
        except AdapterError as exc:
            raise HTTPException(status_code=500, detail="upstream adapter error") from exc

    return app
