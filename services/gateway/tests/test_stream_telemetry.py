"""docs/16 §4: a yielded SSE frame must not leak the provider context to its caller."""

import asyncio
import logging
from types import SimpleNamespace

import pytest
from opentelemetry import context

from app.execution.streaming.engine import StreamingChat
from app.providers import FakeProvider


@pytest.mark.asyncio
async def test_consumer_can_close_provider_iterator_in_another_task(caplog):
    plan = SimpleNamespace(
        provider=FakeProvider(), route=SimpleNamespace(provider="cheap", model="fake"), attempt_no=1
    )
    chat = SimpleNamespace(request=SimpleNamespace(messages=[]), max_output_tokens=10)
    before = context.get_current()
    events = StreamingChat._provider_stream(chat, plan)
    with caplog.at_level(logging.ERROR, logger="opentelemetry.context"):
        await anext(events)
        await asyncio.create_task(events.aclose())
    assert "Failed to detach context" not in caplog.text
    assert context.get_current() is before
