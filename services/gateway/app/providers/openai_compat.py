from __future__ import annotations

import httpx

from ..schemas import ChatMessage
from .base import ProviderError, ProviderResult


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
                usage_source="unknown",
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
                usage_source="unknown",
            )

        return ProviderResult(
            content=content,
            model=result_model,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            usage_source="provider",
        )
