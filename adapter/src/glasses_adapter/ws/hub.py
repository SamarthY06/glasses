"""GET /v1/ws: device map, per-device replay logs and seq, non-blocking send_to/broadcast (ClientSink)."""

from __future__ import annotations

import asyncio
import json
import logging
import time
from collections.abc import Callable, Coroutine
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any

from aiohttp import WSMsgType, web

from glasses_adapter import PROTOCOL
from glasses_adapter.core import wire
from glasses_adapter.core.ports import BackendInfo
from glasses_adapter.http.respond import json_error
from glasses_adapter.ws.connection import DeviceConnection
from glasses_adapter.ws.handlers import dispatch
from glasses_adapter.ws.replay import ReplayLog

if TYPE_CHECKING:
    from glasses_adapter.core.pipeline import Pipeline

CLOSE_GOING_AWAY = 1001
CLOSE_UNSUPPORTED_DATA = 1003
CLOSE_TRY_AGAIN = 1013
CLOSE_BAD_HELLO = 4400
CLOSE_TOKEN_ROTATED = 4401
CLOSE_HELLO_TIMEOUT = 4408
CLOSE_REPLACED = 4409
CLOSE_PROTOCOL = 4426

DEVICE_CAP_RETRY_S = 5  # too many devices: a short retry, unlike the 60 s auth lockout


@dataclass(frozen=True)
class HubConfig:
    max_devices: int = 4
    hello_timeout_s: float = 5.0
    idle_timeout_s: float = 45.0
    heartbeat_s: float = 20.0
    max_message_bytes: int = 65536
    max_ask_text_chars: int = 2000
    send_queue_size: int = 256
    replay_max_items: int = 500
    replay_max_age_s: float = 600.0


class Hub:
    def __init__(
        self,
        *,
        session_id: str,
        pipeline_ref: Callable[[], Pipeline],
        backend: Callable[[], BackendInfo],
        limits: dict[str, int],
        log: logging.Logger,
        cfg: HubConfig | None = None,
    ) -> None:
        self.session_id = session_id
        self._pipeline_ref = pipeline_ref
        self._backend = backend
        self._limits = dict(limits)
        self.log = log
        self.cfg = cfg or HubConfig()
        self._devices: dict[str, DeviceConnection] = {}
        self._logs: dict[str, ReplayLog] = {}
        self._sockets: set[DeviceConnection] = set()
        self._tasks: set[asyncio.Task[None]] = set()
        self._accepting = True

    @property
    def max_ask_text_chars(self) -> int:
        return self.cfg.max_ask_text_chars

    # ------------------------------------------------------------------ ClientSink

    def send_to(self, device_id: str, payload: dict[str, object]) -> None:
        log = self._logs.get(device_id)
        if log is None:
            log = self._logs[device_id] = ReplayLog(self.cfg.replay_max_items, self.cfg.replay_max_age_s)
        stamped = log.append(payload, time.monotonic())
        conn = self._devices.get(device_id)
        if conn is not None:
            conn.enqueue(stamped)

    def broadcast(self, payload: dict[str, object]) -> None:
        for device_id in list(self._logs):
            self.send_to(device_id, payload)

    # ------------------------------------------------------------------ lifecycle

    async def close_all(self, code: int, reason: str) -> None:
        conns = list(self._sockets)
        await asyncio.gather(*(c.close(code, reason) for c in conns), return_exceptions=True)

    async def shutdown(self) -> None:
        self._accepting = False
        await self.close_all(CLOSE_GOING_AWAY, "adapter shutting down")
        for t in list(self._tasks):
            t.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)

    def snapshot(self) -> dict[str, object]:
        return {
            "session_id": self.session_id,
            "devices": [
                {
                    "device_id": d,
                    "device_name": c.device_name,
                    "remote": c.remote,
                    "sent": c.sent,
                    "last_seq": self._logs[d].last_seq if d in self._logs else 0,
                }
                for d, c in self._devices.items()
            ],
            "sockets": len(self._sockets),
            "known_devices": len(self._logs),
        }

    def _device_slots_used(self) -> int:
        """Registered devices plus sockets still in their hello. Replaced or dying sockets of a device
        that already reconnected do not count, so a phone's quick reconnects never hit the cap."""
        handshaking = sum(1 for c in self._sockets if c.device_id is None)
        return len(self._devices) + handshaking

    def connected(self, device_id: str) -> bool:
        return device_id in self._devices

    # ------------------------------------------------------------------ WebSocket handler

    async def handle(self, request: web.Request) -> web.StreamResponse:
        if not self._accepting:
            return json_error(503, "E_INTERNAL", "adapter is shutting down")
        if self._device_slots_used() >= self.cfg.max_devices:
            return json_error(
                429, "E_RATE_LIMITED", "too many devices connected", {"Retry-After": str(DEVICE_CAP_RETRY_S)}
            )
        ws = web.WebSocketResponse(
            heartbeat=self.cfg.heartbeat_s,
            max_msg_size=self.cfg.max_message_bytes,
            compress=False,
            autoping=True,
        )
        if not ws.can_prepare(request).ok:
            return json_error(400, "E_BAD_REQUEST", "expected a WebSocket upgrade")
        await ws.prepare(request)
        conn = DeviceConnection(
            ws,
            self.log,
            queue_size=self.cfg.send_queue_size,
            on_overflow=self._on_overflow,
            remote=request.remote,
        )
        self._sockets.add(conn)
        conn.start_writer()
        try:
            if await self._handshake(conn):
                await self._receive_loop(conn)
        except asyncio.CancelledError:
            raise
        except Exception:
            self.log.exception("ws.handler_error", extra={"device_id": conn.device_id})
        finally:
            self._sockets.discard(conn)
            if conn.device_id is not None and self._devices.get(conn.device_id) is conn:
                del self._devices[conn.device_id]
                self.log.info("ws.disconnected", extra={"device_id": conn.device_id})
            if not ws.closed:
                await conn.flush(0.5)
                await conn.close(CLOSE_GOING_AWAY, "closing")
            await conn.stop_writer()
        return ws

    async def _handshake(self, conn: DeviceConnection) -> bool:
        ws = conn.ws
        try:
            msg = await ws.receive(timeout=self.cfg.hello_timeout_s)
        except TimeoutError:
            await conn.close(CLOSE_HELLO_TIMEOUT, "no hello within 5 s")
            return False
        if msg.type == WSMsgType.BINARY:
            await conn.close(CLOSE_UNSUPPORTED_DATA, "binary frames are not allowed")
            return False
        if msg.type != WSMsgType.TEXT:
            return False
        if self._protocol_mismatch(msg.data):
            await conn.close(CLOSE_PROTOCOL, "unsupported protocol")
            return False
        parsed = wire.parse_client_message(msg.data, self.cfg.max_ask_text_chars)
        if not isinstance(parsed, wire.Hello):
            await conn.close(CLOSE_BAD_HELLO, "first message must be a valid hello")
            return False
        if parsed.protocol != PROTOCOL:
            await conn.close(CLOSE_PROTOCOL, "unsupported protocol")
            return False
        self._register(conn, parsed)
        return True

    @staticmethod
    def _protocol_mismatch(text: str) -> bool:
        """A hello-shaped message with another protocol number gets 4426 even if other fields differ."""
        try:
            obj = json.loads(text)
        except ValueError:
            return False
        if not isinstance(obj, dict) or obj.get("type") != "hello":
            return False
        proto = obj.get("protocol")
        return isinstance(proto, int) and not isinstance(proto, bool) and proto != PROTOCOL

    def _register(self, conn: DeviceConnection, hello: wire.Hello) -> None:
        """Welcome, replay and registration in one synchronous step, so nothing interleaves."""
        device_id = hello.device_id
        old = self._devices.get(device_id)
        if old is not None and old is not conn:
            self._spawn(old.close(CLOSE_REPLACED, "replaced by a newer connection"))
        conn.device_id = device_id
        conn.device_name = hello.device_name
        now = time.monotonic()
        log = self._logs.get(device_id)
        resume = "none"
        replay: list[dict[str, object]] = []
        if hello.resume is not None:
            missed = None
            if hello.resume.session_id == self.session_id and log is not None:
                missed = log.since(hello.resume.last_seq, now)
            elif hello.resume.session_id == self.session_id and log is None and hello.resume.last_seq == 0:
                missed = []
            if missed is None:
                resume = "reset"
                log = None  # seq restarts at 1 for this device
            else:
                resume = "replayed"
                replay = missed
        if log is None:
            log = self._logs[device_id] = ReplayLog(self.cfg.replay_max_items, self.cfg.replay_max_age_s)
        conn.enqueue(wire.welcome(self.session_id, resume, len(replay), self._backend(), self._limits))
        for m in replay:
            conn.enqueue(m)
        self._devices[device_id] = conn
        self.log.info(
            "ws.hello",
            extra={"device_id": device_id, "resume": resume, "replayed": len(replay), "remote": conn.remote},
        )

    async def _receive_loop(self, conn: DeviceConnection) -> None:
        ws = conn.ws
        while not ws.closed:
            try:
                msg = await ws.receive(timeout=self.cfg.idle_timeout_s)
            except TimeoutError:
                await conn.close(CLOSE_GOING_AWAY, "idle")
                return
            if msg.type == WSMsgType.TEXT:
                await dispatch(conn, msg.data, self, self._pipeline_ref())
            elif msg.type == WSMsgType.BINARY:
                await conn.close(CLOSE_UNSUPPORTED_DATA, "binary frames are not allowed")
                return
            elif msg.type == WSMsgType.ERROR:
                self.log.info("ws.error", extra={"device_id": conn.device_id, "error": str(ws.exception())})
                return
            else:  # CLOSE, CLOSING, CLOSED
                return

    def _on_overflow(self, conn: DeviceConnection) -> None:
        self._spawn(conn.close(CLOSE_TRY_AGAIN, "send queue overflow"))

    def _spawn(self, coro: Coroutine[Any, Any, None]) -> None:
        task = asyncio.ensure_future(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
