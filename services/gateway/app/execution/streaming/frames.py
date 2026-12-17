"""SSE wire format shared by successful and interrupted streams."""

from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

from app.enums import StreamEventKind, UsageSource
from app.ledger.money import as_float
from app.providers import StreamEvent
from app.routing.attempts import AttemptPlan


def sse(event: str, data: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


@dataclass(frozen=True)
class StreamFrames:
    request_id: str

    def delta(self, event: StreamEvent) -> str:
        data: dict[str, Any] = {
            "request_id": self.request_id,
            "content": event.content,
        }
        if event.tool_call_delta:
            data["tool_calls"] = event.tool_call_delta
        return sse(StreamEventKind.DELTA, data)

    def done(
        self,
        plan: AttemptPlan,
        event: StreamEvent,
        *,
        actual_micros: int,
        overage_micros: int,
        fallback_used: bool,
    ) -> str:
        usage = None
        if event.usage_source == UsageSource.PROVIDER:
            usage = {
                "prompt_tokens": event.prompt_tokens,
                "completion_tokens": event.completion_tokens,
            }
        return sse(
            StreamEventKind.DONE,
            {
                "request_id": self.request_id,
                "finish_reason": event.finish_reason,
                "incomplete": event.incomplete,
                "usage_source": event.usage_source,
                "usage": usage,
                "cost": as_float(actual_micros),
                "overage": as_float(overage_micros),
                "provider": plan.route.provider,
                "model": plan.route.model,
                "fallback_used": fallback_used,
            },
        )

    def done_incomplete(self, reason: str, fallback_used: bool) -> str:
        return sse(
            StreamEventKind.DONE,
            {
                "request_id": self.request_id,
                "finish_reason": None,
                "incomplete": True,
                "usage_source": UsageSource.UNKNOWN,
                "usage": None,
                "cost": 0,
                "overage": 0,
                "fallback_used": fallback_used,
                "error": reason,
            },
        )

    def error(self, code: str, message: str) -> str:
        return sse(
            StreamEventKind.ERROR,
            {
                "request_id": self.request_id,
                "code": code,
                "message": message,
            },
        )
