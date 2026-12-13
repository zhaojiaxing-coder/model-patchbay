"""Local-only FakeProvider scenarios for the desktop demo. No production flags."""

import asyncio
import os
from collections.abc import AsyncIterator

import uvicorn

from app.main import create_app
from app.providers import FakeProvider, ProviderError, StreamEvent
from app.schemas import ChatMessage


class DemoProvider(FakeProvider):
    async def stream(
        self, messages: list[ChatMessage], model: str, **kwargs: object
    ) -> AsyncIterator[StreamEvent]:
        text = messages[-1].content
        if "演示回退" in text:
            raise ProviderError("demo pre-content failure")
        async for event in super().stream(messages, model, **kwargs):
            yield event
            if event.visible and "演示断流" in text:
                raise ProviderError("demo interrupted stream")
            if event.visible and "演示停止" in text:
                await asyncio.sleep(0.6)


if __name__ == "__main__":
    if os.getenv("PATCHBAY_FAKE_DEMO") != "1":
        raise SystemExit("Set PATCHBAY_FAKE_DEMO=1 in a dedicated local demo environment")
    app = create_app(providers={"cheap": DemoProvider("cheap"), "strong": FakeProvider("strong")})
    uvicorn.run(app, host="127.0.0.1", port=18000)
