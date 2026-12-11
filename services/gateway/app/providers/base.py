from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol

from ..schemas import ChatMessage


@dataclass(frozen=True)
class ProviderResult:
    content: str
    model: str
    prompt_tokens: int
    completion_tokens: int
    usage_source: str = "provider"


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
