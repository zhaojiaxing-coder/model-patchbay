"""Keep stream cancellation from overtaking outstanding ledger writes."""

import asyncio
from collections.abc import Callable
from contextlib import suppress
from typing import Any, TypeVar

from starlette.concurrency import run_in_threadpool

T = TypeVar("T")


class StreamIO:
    def __init__(self) -> None:
        self.pending: asyncio.Task | None = None
        self.cleanup_task: asyncio.Task | None = None

    async def run(self, func: Callable[..., T], **kwargs: Any) -> T:
        task = asyncio.create_task(run_in_threadpool(func, **kwargs))
        self.pending = task
        try:
            return await asyncio.shield(task)
        finally:
            if task.done():
                self.pending = None

    async def cleanup(self, func: Callable, **kwargs: Any) -> None:
        if self.cleanup_task is None:
            self.cleanup_task = asyncio.create_task(self._after_pending(func, **kwargs))
        with suppress(asyncio.CancelledError):
            await asyncio.shield(self.cleanup_task)

    async def _after_pending(self, func: Callable, **kwargs: Any) -> None:
        if self.pending is not None:
            with suppress(Exception, asyncio.CancelledError):
                await self.pending
            self.pending = None
        # A failed cleanup leaves the reservation for startup reconciliation.
        with suppress(Exception):
            await self.run(func, **kwargs)
