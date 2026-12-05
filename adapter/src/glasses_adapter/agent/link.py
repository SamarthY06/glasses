"""One NDJSON connection to agentd: id-matched futures, ordered writes, events dispatched in stream order."""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
from collections.abc import Callable
from pathlib import Path
from typing import Any

from glasses_adapter.agent.protocol import MAX_LINE_BYTES
from glasses_adapter.core.ports import AgentCallError

_log = logging.getLogger("glasses_adapter.agent.link")


class AgentClosed(Exception):
    """The connection closed (EOF, reset, oversized line, or close())."""


class AgentLink:
    def __init__(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        on_event: Callable[[dict[str, Any]], None],
    ) -> None:
        self._reader = reader
        self._writer = writer
        self._on_event = on_event
        self._pending: dict[int, asyncio.Future[dict[str, Any]]] = {}
        self._next_id = 1
        self._write_lock = asyncio.Lock()
        self._closed = asyncio.Event()
        self.close_reason: str | None = None
        self._reader_task = asyncio.get_running_loop().create_task(self._read_loop(), name="glasses-agent-reader")

    @classmethod
    async def open(cls, path: Path, on_event: Callable[[dict[str, Any]], None]) -> AgentLink:
        reader, writer = await asyncio.open_unix_connection(str(path), limit=MAX_LINE_BYTES + 1)
        return cls(reader, writer, on_event)

    @property
    def closed(self) -> bool:
        return self._closed.is_set()

    async def call(self, op: dict[str, Any], timeout_s: float = 10.0) -> dict[str, Any]:
        """Send one op and return its `data`. Raises AgentCallError, AgentClosed or TimeoutError."""
        if self._closed.is_set():
            raise AgentClosed(self.close_reason or "closed")
        req_id = self._next_id
        self._next_id += 1
        frame = dict(op)
        frame["id"] = req_id
        line = json.dumps(frame, separators=(",", ":"), ensure_ascii=False).encode() + b"\n"
        if len(line) > MAX_LINE_BYTES:
            raise ValueError("op line exceeds 1 MiB")
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending[req_id] = fut
        try:
            async with self._write_lock:
                if self._closed.is_set():
                    raise AgentClosed(self.close_reason or "closed")
                self._writer.write(line)
                await self._writer.drain()
        except (ConnectionError, OSError) as e:
            self._pending.pop(req_id, None)
            self._mark_closed(f"write failed: {type(e).__name__}")
            raise AgentClosed(self.close_reason or "closed") from e
        except BaseException:
            self._pending.pop(req_id, None)
            raise
        try:
            return await asyncio.wait_for(fut, timeout_s)
        finally:
            self._pending.pop(req_id, None)

    async def wait_closed(self) -> None:
        await self._closed.wait()

    async def close(self) -> None:
        self._mark_closed("closed by adapter")
        self._reader_task.cancel()
        with contextlib.suppress(asyncio.CancelledError, Exception):
            await self._reader_task
        with contextlib.suppress(Exception):
            await self._writer.wait_closed()

    # -- internals ---------------------------------------------------------------------

    def _mark_closed(self, reason: str) -> None:
        if self._closed.is_set():
            return
        self.close_reason = self.close_reason or reason
        self._closed.set()
        with contextlib.suppress(Exception):
            self._writer.close()
        pending = list(self._pending.values())
        self._pending.clear()
        for fut in pending:
            if not fut.done():
                fut.set_exception(AgentClosed(reason))

    async def _read_loop(self) -> None:
        reason = "eof"
        try:
            while True:
                try:
                    line = await self._reader.readline()
                except (ValueError, asyncio.LimitOverrunError):
                    reason = "line over 1 MiB"
                    _log.warning("agent.line_too_long")
                    return
                if not line:
                    return
                if not line.endswith(b"\n"):
                    return  # partial line at EOF
                try:
                    obj = json.loads(line)
                except ValueError:
                    _log.warning("agent.bad_json")
                    continue
                if isinstance(obj, dict):
                    self._dispatch(obj)
        except (ConnectionError, OSError) as e:
            reason = f"read failed: {type(e).__name__}"
        except asyncio.CancelledError:
            reason = "closed by adapter"
            raise
        finally:
            self._mark_closed(reason)

    def _dispatch(self, obj: dict[str, Any]) -> None:
        if "ev" in obj and "id" not in obj:
            try:
                self._on_event(obj)
            except Exception:
                _log.exception("agent.event_handler_failed")
            return
        if "ok" not in obj:
            return
        req_id = obj.get("id")
        if not isinstance(req_id, int) or isinstance(req_id, bool):
            # frame-level error (bad_frame, slow_client): the server closes next
            self.close_reason = str(obj.get("code") or "error")
            return
        fut = self._pending.get(req_id)
        if fut is None or fut.done():
            return
        if obj.get("ok") is True:
            data = obj.get("data")
            fut.set_result(data if isinstance(data, dict) else {})
        else:
            data = obj.get("data")
            fut.set_exception(
                AgentCallError(
                    str(obj.get("code") or "internal"),
                    str(obj.get("error") or ""),
                    data if isinstance(data, dict) else None,
                )
            )
