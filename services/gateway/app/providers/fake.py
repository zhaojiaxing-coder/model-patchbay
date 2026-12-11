from __future__ import annotations

from ..schemas import ChatMessage
from .base import ProviderError, ProviderResult


class FakeProvider:
    """Deterministic provider for tests and local demos."""

    def __init__(self, name: str = "fake", fail_times: int = 0) -> None:
        self.name = name
        self.fail_times = fail_times

    async def chat(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> ProviderResult:
        if self.fail_times > 0:
            self.fail_times -= 1
            raise ProviderError(f"{self.name}: simulated provider failure")

        last = messages[-1].content if messages else ""
        content = f"[{self.name}] {last}"
        prompt_tokens = max(1, sum(len(m.content) for m in messages) // 4)
        completion_tokens = max(1, len(content) // 4)
        return ProviderResult(
            content=content,
            model=model,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            usage_source="provider",
        )
