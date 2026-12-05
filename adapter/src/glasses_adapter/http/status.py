"""GET /v1/status: debug snapshot. Not a contract; never contains tokens."""

from __future__ import annotations

from collections.abc import Awaitable, Callable

from aiohttp import web

from glasses_adapter.http.respond import json_ok

Handler = Callable[[web.Request], Awaitable[web.StreamResponse]]


def make_status_handler(snapshot: Callable[[], Awaitable[dict[str, object]]]) -> Handler:
    async def handle_status(request: web.Request) -> web.StreamResponse:
        return json_ok(200, await snapshot())

    return handle_status
