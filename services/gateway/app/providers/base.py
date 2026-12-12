from __future__ import annotations

from collections.abc import AsyncIterator
from dataclasses import dataclass
from typing import Any, Protocol

from ..enums import UsageSource
from ..schemas import ChatMessage


@dataclass(frozen=True)
class ProviderResult:
    content: str
    model: str
    prompt_tokens: int
    completion_tokens: int
    usage_source: str = UsageSource.PROVIDER


@dataclass(frozen=True)
class StreamEvent:
    kind: str  # "delta" | "done"
    content: str = ""
    tool_call_delta: dict[str, Any] | None = None
    finish_reason: str | None = None
    prompt_tokens: int = 0
    completion_tokens: int = 0
    usage_source: str = UsageSource.UNKNOWN
    incomplete: bool = False
    visible: bool = False  # non-empty text or tool arguments; role/id/name don't count


class ProviderError(Exception):
    pass


class Provider(Protocol):
    name: str

    async def chat(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> ProviderResult:
        ...

    def stream(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> AsyncIterator[StreamEvent]:
        ...
