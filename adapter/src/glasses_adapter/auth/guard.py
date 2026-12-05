"""aiohttp middleware: Origin refusal, per-IP lockout, bearer check. Only GET /health is open."""

from __future__ import annotations

from collections import deque
from collections.abc import Awaitable, Callable

from aiohttp import web

from glasses_adapter.auth.verify import extract_bearer, verify_token
from glasses_adapter.core.clock import Clock
from glasses_adapter.http.respond import json_error

Handler = Callable[[web.Request], Awaitable[web.StreamResponse]]

OPEN_PATHS = frozenset({"/health"})
MAX_FAILURES = 10
WINDOW_S = 60.0
LOCKOUT_S = 60.0


class AuthGuard:
    def __init__(self, token: str, clock: Clock) -> None:
        self._token = token
        self._clock = clock
        self._failures: dict[str, deque[float]] = {}
        self._locked_until: dict[str, float] = {}

    def set_token(self, token: str) -> None:
        self._token = token

    def is_locked(self, ip: str) -> bool:
        until = self._locked_until.get(ip)
        if until is None:
            return False
        if self._clock.monotonic() >= until:
            del self._locked_until[ip]
            return False
        return True

    def record_failure(self, ip: str) -> None:
        now = self._clock.monotonic()
        q = self._failures.setdefault(ip, deque())
        q.append(now)
        while q and now - q[0] > WINDOW_S:
            q.popleft()
        if len(q) >= MAX_FAILURES:
            self._locked_until[ip] = now + LOCKOUT_S
            q.clear()

    def sweep(self) -> None:
        now = self._clock.monotonic()
        for ip in [ip for ip, until in self._locked_until.items() if now >= until]:
            del self._locked_until[ip]
        for ip in list(self._failures):
            q = self._failures[ip]
            while q and now - q[0] > WINDOW_S:
                q.popleft()
            if not q:
                del self._failures[ip]

    def check(self, request: web.Request) -> web.Response | None:
        """None if the request may proceed, else the error response."""
        if request.headers.get("Origin") is not None:
            return json_error(403, "E_FORBIDDEN", "browser requests are not allowed")
        if request.path in OPEN_PATHS and request.method in ("GET", "HEAD"):
            return None
        ip = request.remote or "unknown"
        if self.is_locked(ip):
            return json_error(429, "E_RATE_LIMITED", "too many failed attempts; retry in 60 s", {"Retry-After": "60"})
        presented = extract_bearer(request.headers.get("Authorization"))
        if not verify_token(presented, self._token):
            self.record_failure(ip)
            return json_error(401, "E_UNAUTHORIZED", "missing or invalid bearer token")
        return None

    @web.middleware
    async def middleware(self, request: web.Request, handler: Handler) -> web.StreamResponse:
        denied = self.check(request)
        if denied is not None:
            return denied
        return await handler(request)
