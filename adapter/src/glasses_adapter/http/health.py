"""GET /health: unauthenticated liveness probe (http_health_response.schema.json)."""

from __future__ import annotations

from aiohttp import web

from glasses_adapter import PROTOCOL, __version__
from glasses_adapter.http.respond import json_ok


async def handle_health(request: web.Request) -> web.Response:
    return json_ok(200, {"ok": True, "name": "glasses-adapter", "adapter_version": __version__, "protocol": PROTOCOL})
