from __future__ import annotations

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer

from glasses_adapter.auth.guard import AuthGuard
from tests.helpers import TEST_TOKEN, auth_headers


class Clock:
    def __init__(self) -> None:
        self.t = 0.0

    def now_ms(self) -> int:
        return int(self.t * 1000)

    def monotonic(self) -> float:
        return self.t


async def make_client(guard: AuthGuard) -> TestClient:  # type: ignore[type-arg]
    app = web.Application(middlewares=[guard.middleware])

    async def ok(request: web.Request) -> web.Response:
        return web.json_response({"ok": True})

    app.router.add_get("/health", ok)
    app.router.add_get("/v1/status", ok)
    client = TestClient(TestServer(app))
    await client.start_server()
    return client


async def test_health_open_others_need_token() -> None:
    clock = Clock()
    client = await make_client(AuthGuard(TEST_TOKEN, clock))
    try:
        assert (await client.get("/health")).status == 200
        r = await client.get("/v1/status")
        assert r.status == 401 and (await r.json())["error"] == "E_UNAUTHORIZED"
        assert (await client.get("/v1/status", headers=auth_headers())).status == 200
        r = await client.get("/v1/status?token=" + TEST_TOKEN)
        assert r.status == 401
    finally:
        await client.close()


async def test_origin_refused() -> None:
    client = await make_client(AuthGuard(TEST_TOKEN, Clock()))
    try:
        r = await client.get("/v1/status", headers={**auth_headers(), "Origin": "http://evil.example"})
        assert r.status == 403 and (await r.json())["error"] == "E_FORBIDDEN"
        assert (await client.get("/health", headers={"Origin": "http://x"})).status == 403
    finally:
        await client.close()


async def test_lockout_and_expiry() -> None:
    clock = Clock()
    guard = AuthGuard(TEST_TOKEN, clock)
    client = await make_client(guard)
    try:
        for _ in range(10):
            assert (await client.get("/v1/status", headers=auth_headers("wrong"))).status == 401
        r = await client.get("/v1/status", headers=auth_headers())
        assert r.status == 429  # locked even with the right token
        clock.t += 61
        guard.sweep()
        assert (await client.get("/v1/status", headers=auth_headers())).status == 200
    finally:
        await client.close()


async def test_set_token() -> None:
    guard = AuthGuard(TEST_TOKEN, Clock())
    client = await make_client(guard)
    try:
        guard.set_token("n" * 43)
        assert (await client.get("/v1/status", headers=auth_headers())).status == 401
        assert (await client.get("/v1/status", headers=auth_headers("n" * 43))).status == 200
    finally:
        await client.close()
