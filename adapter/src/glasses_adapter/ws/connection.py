"""One phone WebSocket: bounded send queue drained by a writer task, close helpers."""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
from collections.abc import Callable

from aiohttp import web

_CLOSE = object()


class DeviceConnection:
    def __init__(
        self,
        ws: web.WebSocketResponse,
        log: logging.Logger,
        *,
        queue_size: int = 256,
        on_overflow: Callable[[DeviceConnection], None] | None = None,
        remote: str | None = None,
    ) -> None:
        self.ws = ws
        self.device_id: str | None = None
        self.device_name: str | None = None
        self.remote = remote
        self._log = log
        self._queue: asyncio.Queue[object] = asyncio.Queue(maxsize=queue_size)
        self._on_overflow = on_overflow
        self._writer: asyncio.Task[None] | None = None
        self._closing = False
        self.sent = 0

    @property
    def closing(self) -> bool:
        return self._closing or self.ws.closed

    def start_writer(self) -> None:
        if self._writer is None:
            self._writer = asyncio.get_running_loop().create_task(self._write_loop(), name="glasses-ws-writer")

    def enqueue(self, msg: dict[str, object]) -> bool:
        """Queue one message without blocking. False (and a 1013 close) if the queue is full."""
        if self.closing:
            return False
        try:
            self._queue.put_nowait(msg)
        except asyncio.QueueFull:
            self._log.warning("ws.queue_overflow", extra={"device_id": self.device_id})
            self._closing = True
            if self._on_overflow is not None:
                self._on_overflow(self)
            return False
        return True

    async def close(self, code: int, reason: str) -> None:
        self._closing = True
        if not self.ws.closed:
            with contextlib.suppress(Exception):
                await self.ws.close(code=code, message=reason.encode()[:120])
        await self.stop_writer()

    async def stop_writer(self) -> None:
        task, self._writer = self._writer, None
        if task is None:
            return
        if not task.done():
            task.cancel()
        with contextlib.suppress(asyncio.CancelledError, Exception):
            await task

    async def flush(self, timeout_s: float = 1.0) -> None:
        """Wait until queued messages are written (best effort, used before a deliberate close)."""
        if self.ws.closed or self._writer is None:
            return
        with contextlib.suppress(TimeoutError):
            await asyncio.wait_for(self._queue.join(), timeout_s)

    async def _write_loop(self) -> None:
        try:
            while True:
                msg = await self._queue.get()
                try:
                    if msg is _CLOSE or self.ws.closed:
                        return
                    await self.ws.send_str(json.dumps(msg, ensure_ascii=False, separators=(",", ":")))
                    self.sent += 1
                finally:
                    self._queue.task_done()
        except asyncio.CancelledError:
            raise
        except Exception as e:  # noqa: BLE001 - a broken socket ends this writer only
            self._log.info("ws.write_failed", extra={"device_id": self.device_id, "error": type(e).__name__})
