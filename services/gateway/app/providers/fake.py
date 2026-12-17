from __future__ import annotations

from collections.abc import AsyncIterator

from app.enums import StreamEventKind

from ..enums import UsageSource
from ..schemas import ChatMessage
from .base import ProviderError, ProviderResult, StreamEvent


class FakeProvider:
    """Deterministic provider for tests and local demos."""

    def __init__(
        self,
        name: str = "fake",
        fail_times: int = 0,
        fail_after_chunks: int | None = None,
        omit_done: bool = False,
        usage_source: str = UsageSource.PROVIDER,
    ) -> None:
        self.name = name
        self.fail_times = fail_times
        self.fail_after_chunks = fail_after_chunks
        self.omit_done = omit_done
        self.usage_source = usage_source

    async def chat(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> ProviderResult:
        if self.fail_times > 0:
            self.fail_times -= 1
            raise ProviderError(f"{self.name}: simulated provider failure")

        content = self._content(messages)
        prompt_tokens = self._prompt_tokens(messages)
        completion_tokens = max(1, len(content) // 4)
        return ProviderResult(
            content=content,
            model=model,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            usage_source=self.usage_source,
        )

    async def stream(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> AsyncIterator[StreamEvent]:
        if self.fail_times > 0:
            self.fail_times -= 1
            raise ProviderError(f"{self.name}: simulated provider failure")

        content = self._content(messages)
        chunks = [content[i : i + 4] for i in range(0, len(content), 4)]
        for index, chunk in enumerate(chunks):
            if self.fail_after_chunks is not None and index >= self.fail_after_chunks:
                raise ProviderError(f"{self.name}: simulated mid-stream failure")
            yield StreamEvent(kind=StreamEventKind.DELTA, content=chunk, visible=True)

        if self.fail_after_chunks is not None:
            raise ProviderError(f"{self.name}: simulated mid-stream failure")

        if self.omit_done:
            return

        yield StreamEvent(
            kind=StreamEventKind.DONE,
            finish_reason="stop",
            prompt_tokens=self._prompt_tokens(messages),
            completion_tokens=max(1, len(content) // 4),
            usage_source=self.usage_source,
            incomplete=False,
        )

    def _content(self, messages: list[ChatMessage]) -> str:
        last = messages[-1].content if messages else ""
        return f"[{self.name}] {last}"

    @staticmethod
    def _prompt_tokens(messages: list[ChatMessage]) -> int:
        return max(1, sum(len(m.content) for m in messages) // 4)
