"""Shared HTTP admission, before idempotency, reservation or SSE headers."""

from __future__ import annotations

import logging
import time
from uuid import uuid4

from fastapi import HTTPException
from psycopg import Error as DatabaseError
from starlette.concurrency import run_in_threadpool

from app.admission.guardrails import contains_payment_card
from app.config import settings
from app.enums import Task, Tier, TraceStatus
from app.ledger import Ledger
from app.schemas import ChatMessage, ChatOptions, ChatRequest


async def admit(request: ChatRequest, ledger: Ledger, *, eval_mode: bool) -> ChatOptions:
    task = str(request.metadata.get("task", Task.FAQ_ANSWER))
    scope = str(request.metadata.get("scope", settings.default_scope))
    prompt_version = str(request.metadata.get("prompt_version", settings.default_prompt_version))
    idempotency_key = _optional_str(request.metadata.get("idempotency_key"))
    force_tier = _optional_str(request.metadata.get("force_tier"))
    if not eval_mode or force_tier not in (Tier.CHEAP, Tier.STRONG):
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

    if not await run_in_threadpool(ledger.scope_exists, scope):
        raise HTTPException(status_code=404, detail=f"budget scope not found: {scope}")

    checked_at = time.perf_counter()
    if await run_in_threadpool(contains_payment_card, request.messages):
        request_id = f"req_{uuid4().hex}"
        status = TraceStatus.GUARDRAIL_PAYMENT_CARD
        headers = {}
        try:
            await run_in_threadpool(
                ledger.save_trace,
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

    return ChatOptions(
        task=task,
        scope=scope,
        prompt_version=prompt_version,
        max_output_tokens=max_output_tokens,
        force_tier=force_tier,
        idempotency_key=idempotency_key,
        session_id=_optional_str(request.metadata.get("session_id")),
    )


def _optional_str(value: object) -> str | None:
    return str(value) if value is not None else None


def _trace_text(value: object, *, max_length: int = 256) -> str | None:
    if value is None:
        return None
    text = str(value).replace("\x00", "\ufffd")
    if contains_payment_card([ChatMessage(role="user", content=text)]):
        return None
    return text[:max_length]
