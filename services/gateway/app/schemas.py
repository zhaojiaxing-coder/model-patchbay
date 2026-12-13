from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Literal

from pydantic import BaseModel, Field


@dataclass(frozen=True)
class ChatOptions:
    task: str
    scope: str
    prompt_version: str
    max_output_tokens: int
    force_tier: str | None
    idempotency_key: str | None
    session_id: str | None


class ChatMessage(BaseModel):
    role: Literal["system", "user", "assistant", "tool"]
    content: str


class ChatRequest(BaseModel):
    model: str | None = None
    messages: list[ChatMessage]
    stream: bool = False
    metadata: dict[str, Any] = Field(default_factory=dict)


class Usage(BaseModel):
    prompt_tokens: int = 0
    completion_tokens: int = 0
    total_tokens: int = 0


class Choice(BaseModel):
    index: int = 0
    message: ChatMessage
    finish_reason: str = "stop"


class ChatResponse(BaseModel):
    id: str
    object: str = "chat.completion"
    created: int
    model: str
    choices: list[Choice]
    usage: Usage
    metadata: dict[str, Any] = Field(default_factory=dict)


class TraceResponse(BaseModel):
    attempts: list[dict[str, Any]] = Field(default_factory=list)
    request_id: str
    session_id: str | None = None
    task: str | None = None
    route_reason: str | None = None
    provider: str | None = None
    model: str | None = None
    prompt_version: str | None = None
    status: str
    total_cost: float
    currency: str
    latency_ms: int | None = None
    created_at: str


class BalanceResponse(BaseModel):
    scope: str
    currency: str
    limit: float
    reserved: float
    spent: float
    available: float
