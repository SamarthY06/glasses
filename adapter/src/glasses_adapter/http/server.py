"""Builds the aiohttp application and starts the TCP listener."""

from __future__ import annotations

import errno
import logging
from collections.abc import Awaitable, Callable

from aiohttp import web

from glasses_adapter.auth.guard import AuthGuard
from glasses_adapter.core.clock import Clock, SystemClock
from glasses_adapter.core.frames import FrameStore
from glasses_adapter.http.frames import make_frames_handler
from glasses_adapter.http.health import handle_health
from glasses_adapter.http.respond import json_error
from glasses_adapter.http.status import make_status_handler
from glasses_adapter.ws.hub import Hub

_log = logging.getLogger("glasses_adapter.http.server")

Handler = Callable[[web.Request], Awaitable[web.StreamResponse]]

_HTTP_CODES = {
    400: "E_BAD_REQUEST",
    401: "E_UNAUTHORIZED",
    403: "E_FORBIDDEN",
    404: "E_NOT_FOUND",
    405: "E_BAD_REQUEST",
    411: "E_LENGTH_REQUIRED",
    413: "E_TOO_LARGE",
    415: "E_UNSUPPORTED_MEDIA",
    429: "E_RATE_LIMITED",
}


class PortInUseError(OSError):
    pass


@web.middleware
async def errors_middleware(request: web.Request, handler: Handler) -> web.StreamResponse:
    try:
        return await handler(request)
    except web.HTTPException as e:
        if e.status < 400:
            raise
        code = _HTTP_CODES.get(e.status, "E_INTERNAL" if e.status >= 500 else "E_BAD_REQUEST")
        return json_error(e.status, code, e.reason or "error")
    except Exception:
        _log.exception("http.unhandled", extra={"path": request.path})
        return json_error(500, "E_INTERNAL", "internal error")


def build_app(
    *,
    guard: AuthGuard,
    hub: Hub,
    frames: FrameStore,
    status: Callable[[], Awaitable[dict[str, object]]],
    clock: Clock | None = None,
    max_frame_bytes: int = 2 * 1024 * 1024,
) -> web.Application:
    app = web.Application(middlewares=[errors_middleware, guard.middleware], client_max_size=4 * 1024 * 1024)
    app.router.add_get("/health", handle_health)
    app.router.add_get("/v1/ws", hub.handle)
    app.router.add_put("/v1/frames/{turn_id}", make_frames_handler(frames, clock or SystemClock(), max_frame_bytes))
    app.router.add_get("/v1/status", make_status_handler(status))
    return app


async def start_http(app: web.Application, host: str, port: int) -> tuple[web.AppRunner, int]:
    runner = web.AppRunner(app, access_log=None, handle_signals=False)
    await runner.setup()
    site = web.TCPSite(runner, host, port, reuse_address=True)
    try:
        await site.start()
    except OSError as e:
        await runner.cleanup()
        if e.errno == errno.EADDRINUSE:
            _log.error(
                "http.port_in_use",
                extra={
                    "port": port,
                    "hint": f"another process holds the port; see: lsof -iTCP:{port} -sTCP:LISTEN",
                },
            )
            raise PortInUseError(e.errno, f"port {port} is already in use") from e
        raise
    bound = port
    for addr in runner.addresses:
        if isinstance(addr, tuple) and len(addr) >= 2:
            bound = int(addr[1])
            break
    _log.info("http.listening", extra={"port": bound, "host": host})
    return runner, bound
