"""JSON response helpers (non-2xx bodies follow http_error.schema.json)."""

from __future__ import annotations

from aiohttp import web


def json_ok(status: int, body: dict[str, object]) -> web.Response:
    return web.json_response(body, status=status)


def json_error(status: int, code: str, message: str, headers: dict[str, str] | None = None) -> web.Response:
    return web.json_response({"error": code, "message": message[:500]}, status=status, headers=headers)
