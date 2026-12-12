from __future__ import annotations

import json
from collections.abc import AsyncIterator

import httpx

from ..enums import UsageSource
from ..schemas import ChatMessage
from .base import ProviderError, ProviderResult, StreamEvent


class OpenAICompatibleProvider:
    """Minimal OpenAI-compatible adapter (DeepSeek, OpenAI, vLLM, etc.)."""

    def __init__(
        self,
        name: str,
        base_url: str,
        api_key: str,
        timeout_seconds: float = 30.0,
    ) -> None:
        self.name = name
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.timeout_seconds = timeout_seconds

    async def chat(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> ProviderResult:
        payload: dict[str, object] = {
            "model": model,
            "messages": [m.model_dump() for m in messages],
        }
        payload.update(kwargs)

        headers = {"Authorization": f"Bearer {self.api_key}"}
        try:
            async with httpx.AsyncClient(timeout=self.timeout_seconds) as client:
                response = await client.post(
                    f"{self.base_url}/chat/completions",
                    json=payload,
                    headers=headers,
                )
        except httpx.HTTPError as exc:
            raise ProviderError(f"{self.name}: transport error: {exc}") from exc

        if response.status_code >= 400:
            raise ProviderError(
                f"{self.name}: HTTP {response.status_code}: {response.text[:300]}"
            )

        try:
            data = response.json()
        except ValueError as exc:
            raise ProviderError(f"{self.name}: invalid JSON response") from exc

        if not isinstance(data, dict):
            raise ProviderError(f"{self.name}: response is not a JSON object")

        try:
            content = data["choices"][0]["message"]["content"]
            if not isinstance(content, str):
                raise TypeError("content is not a string")
        except (KeyError, IndexError, TypeError) as exc:
            raise ProviderError(f"{self.name}: malformed response") from exc

        usage = data.get("usage")
        result_model = data.get("model", model)
        if (
            not isinstance(usage, dict)
            or "prompt_tokens" not in usage
            or "completion_tokens" not in usage
        ):
            return ProviderResult(
                content=content,
                model=result_model,
                prompt_tokens=0,
                completion_tokens=0,
                usage_source=UsageSource.UNKNOWN,
            )

        try:
            prompt_tokens = int(usage["prompt_tokens"])
            completion_tokens = int(usage["completion_tokens"])
            if prompt_tokens < 0 or completion_tokens < 0:
                raise ValueError("negative usage")
        except (TypeError, ValueError):
            return ProviderResult(
                content=content,
                model=result_model,
                prompt_tokens=0,
                completion_tokens=0,
                usage_source=UsageSource.UNKNOWN,
            )

        return ProviderResult(
            content=content,
            model=result_model,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            usage_source=UsageSource.PROVIDER,
        )

    async def stream(
        self,
        messages: list[ChatMessage],
        model: str,
        **kwargs: object,
    ) -> AsyncIterator[StreamEvent]:
        payload: dict[str, object] = {
            "model": model,
            "messages": [m.model_dump() for m in messages],
            "stream": True,
        }
        payload.update(kwargs)
        payload.setdefault("stream_options", {"include_usage": True})

        headers = {"Authorization": f"Bearer {self.api_key}"}
        finish_reason: str | None = None
        prompt_tokens = 0
        completion_tokens = 0
        saw_usage = False
        saw_done = False

        try:
            async with httpx.AsyncClient(timeout=self.timeout_seconds) as client:
                async with client.stream(
                    "POST",
                    f"{self.base_url}/chat/completions",
                    json=payload,
                    headers=headers,
                ) as response:
                    if response.status_code >= 400:
                        body = (await response.aread()).decode("utf-8", errors="replace")
                        raise ProviderError(
                            f"{self.name}: HTTP {response.status_code}: {body[:300]}"
                        )

                    async for raw_line in response.aiter_lines():
                        line = raw_line.strip()
                        if not line or line.startswith(":"):
                            continue
                        if not line.startswith("data:"):
                            continue
                        data = line[5:].strip()
                        if data == "[DONE]":
                            saw_done = True
                            break

                        try:
                            obj = json.loads(data)
                        except ValueError as exc:
                            raise ProviderError(f"{self.name}: invalid SSE JSON") from exc
                        if not isinstance(obj, dict):
                            continue

                        usage = obj.get("usage")
                        if (
                            isinstance(usage, dict)
                            and "prompt_tokens" in usage
                            and "completion_tokens" in usage
                        ):
                            try:
                                prompt_tokens = int(usage["prompt_tokens"])
                                completion_tokens = int(usage["completion_tokens"])
                                if prompt_tokens < 0 or completion_tokens < 0:
                                    raise ValueError("negative usage")
                                saw_usage = True
                            except (TypeError, ValueError):
                                saw_usage = False

                        choices = obj.get("choices") or []
                        if choices:
                            if not isinstance(choices, list):
                                raise ProviderError(f"{self.name}: choices is not a list")
                            choice = choices[0]
                            if not isinstance(choice, dict):
                                raise ProviderError(f"{self.name}: malformed choice")
                            delta = choice.get("delta") or {}
                            if not isinstance(delta, dict):
                                raise ProviderError(f"{self.name}: malformed delta")
                            content = delta.get("content")
                            if isinstance(content, str) and content:
                                yield StreamEvent(
                                    kind="delta",
                                    content=content,
                                    visible=True,
                                )
                            tool_calls = delta.get("tool_calls")
                            if tool_calls:
                                if not isinstance(tool_calls, list):
                                    raise ProviderError(
                                        f"{self.name}: malformed tool_calls"
                                    )
                                visible = any(
                                    isinstance(tc, dict)
                                    and isinstance(tc.get("function"), dict)
                                    and isinstance(
                                        tc["function"].get("arguments"), str
                                    )
                                    and bool(tc["function"]["arguments"])
                                    for tc in tool_calls
                                )
                                yield StreamEvent(
                                    kind="delta",
                                    tool_call_delta={"tool_calls": tool_calls},
                                    visible=visible,
                                )
                            finish = choice.get("finish_reason")
                            if finish:
                                finish_reason = finish
        except httpx.HTTPError as exc:
            raise ProviderError(f"{self.name}: transport error: {exc}") from exc

        if saw_usage:
            yield StreamEvent(
                kind="done",
                finish_reason=finish_reason,
                prompt_tokens=prompt_tokens,
                completion_tokens=completion_tokens,
                usage_source=UsageSource.PROVIDER,
                incomplete=not saw_done,
            )
        else:
            yield StreamEvent(
                kind="done",
                finish_reason=finish_reason,
                usage_source=UsageSource.UNKNOWN,
                incomplete=not saw_done,
            )
