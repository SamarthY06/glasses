"""Serialised agentd op issuing: one worker drains a queue of coroutine factories in order (PLAN §3.1.4)."""

from __future__ import annotations

import asyncio
import contextlib
from collections.abc import Awaitable, Callable
from typing import Any, TypeVar

T = TypeVar("T")

_Item = tuple[Callable[[], Awaitable[Any]], "asyncio.Future[Any]"]


class OpChain:
    def __init__(self, op_timeout_s: float = 10.0) -> None:
        self._queue: asyncio.Queue[_Item | None] = asyncio.Queue()
        self._task: asyncio.Task[None] | None = None
        self._timeout = op_timeout_s
        self._closed = False

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.get_running_loop().create_task(self._run(), name="glasses-opchain")

    def submit(self, factory: Callable[[], Awaitable[T]]) -> asyncio.Future[T]:
        fut: asyncio.Future[T] = asyncio.get_running_loop().create_future()
        if self._closed:
            fut.set_exception(RuntimeError("op chain closed"))
            return fut
        self._queue.put_nowait((factory, fut))
        return fut

    @property
    def pending(self) -> int:
        return self._queue.qsize()

    async def _run(self) -> None:
        while True:
            item = await self._queue.get()
            if item is None:
                return
            factory, fut = item
            if fut.cancelled():
                continue
            try:
                result = await asyncio.wait_for(factory(), self._timeout)
            except asyncio.CancelledError:
                if not fut.done():
                    fut.cancel()
                raise
            except BaseException as e:  # noqa: BLE001 - every failure belongs to its own future
                if not fut.done():
                    fut.set_exception(e)
            else:
                if not fut.done():
                    fut.set_result(result)

    async def aclose(self) -> None:
        self._closed = True
        if self._task is None:
            return
        # fail whatever is still queued, then stop the worker
        while not self._queue.empty():
            item = self._queue.get_nowait()
            if item is not None and not item[1].done():
                item[1].set_exception(RuntimeError("op chain closed"))
        self._queue.put_nowait(None)
        try:
            await asyncio.wait_for(asyncio.shield(self._task), 2.0)
        except (TimeoutError, asyncio.CancelledError):
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task
        self._task = None
