"""PUT /v1/frames/{turn_id}: one JPEG per question, written atomically into OpenValet's voice workspace."""

from __future__ import annotations

import asyncio
import logging
from collections import deque
from collections.abc import Awaitable, Callable

from aiohttp import web

from glasses_adapter.core.clock import Clock
from glasses_adapter.core.frames import FrameStore
from glasses_adapter.core.ids import is_id
from glasses_adapter.http.respond import json_error, json_ok

Handler = Callable[[web.Request], Awaitable[web.StreamResponse]]

JPEG_MAGIC = b"\xff\xd8\xff"
PUTS_PER_MIN = 60
_log = logging.getLogger("glasses_adapter.http.frames")


def make_frames_handler(frames: FrameStore, clock: Clock, max_bytes: int = 2 * 1024 * 1024) -> Handler:
    puts: dict[str, deque[float]] = {}

    def allow(ip: str) -> bool:
        now = clock.monotonic()
        q = puts.setdefault(ip, deque())
        while q and now - q[0] >= 60.0:
            q.popleft()
        if len(q) >= PUTS_PER_MIN:
            return False
        q.append(now)
        if len(puts) > 1024:  # forget idle IPs
            for k in [k for k, v in puts.items() if not v]:
                del puts[k]
        return True

    async def handle_put_frame(request: web.Request) -> web.StreamResponse:
        turn_id = request.match_info.get("turn_id", "")
        if not is_id(turn_id):
            return json_error(400, "E_BAD_REQUEST", "turn_id is not a valid id")
        ctype = request.headers.get("Content-Type", "").split(";", 1)[0].strip().lower()
        if ctype != "image/jpeg":
            return json_error(415, "E_UNSUPPORTED_MEDIA", "Content-Type must be image/jpeg")
        if not allow(request.remote or "unknown"):
            return json_error(429, "E_RATE_LIMITED", "too many frame uploads", {"Retry-After": "60"})
        length_raw = request.headers.get("Content-Length")
        if length_raw is None:
            return json_error(411, "E_LENGTH_REQUIRED", "Content-Length is required")
        try:
            length = int(length_raw)
        except ValueError:
            return json_error(400, "E_BAD_REQUEST", "Content-Length is not a number")
        if length > max_bytes:
            return json_error(413, "E_TOO_LARGE", f"frame exceeds {max_bytes} bytes")
        if length < len(JPEG_MAGIC):
            return json_error(400, "E_BAD_REQUEST", "body is not a JPEG")
        try:
            data = await request.content.readexactly(length)
        except asyncio.IncompleteReadError:
            return json_error(400, "E_BAD_REQUEST", "body is shorter than Content-Length")
        if not data.startswith(JPEG_MAGIC):
            return json_error(400, "E_BAD_REQUEST", "body is not a JPEG")
        result = await frames.put(turn_id, data)
        if result == "conflict":
            return json_error(409, "E_ID_CONFLICT", "different bytes were already stored for this turn_id")
        _log.info("frame.stored", extra={"turn_id": turn_id, "bytes": len(data), "result": result})
        return json_ok(201 if result == "created" else 200, {"turn_id": turn_id, "bytes": len(data)})

    return handle_put_frame
