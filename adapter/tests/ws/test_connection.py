from __future__ import annotations

import asyncio
import json
from collections.abc import Awaitable, Callable

import aiohttp
import pytest

from glasses_adapter.app import AdapterHandle
from glasses_adapter.ws.connection import DeviceConnection
from tests.helpers import DEVICE_ID, Phone, Schemas, auth_headers

Connect = Callable[..., Awaitable[Phone]]


async def test_welcome_validates(adapter: AdapterHandle, connect: Connect, schemas: Schemas) -> None:
    phone = await connect(adapter)
    welcome = await phone.hello()
    schemas.validate("welcome", welcome)
    assert welcome["resume"] == "none" and welcome["backend"]["state"] == "online"
    await phone.send({"type": "ping", "nonce": 9})
    pong = await phone.expect("pong")
    assert pong == {"type": "pong", "seq": 0, "nonce": 9}
    await phone.close()


async def test_hello_timeout_4408(adapter: AdapterHandle, connect: Connect) -> None:
    phone = await connect(adapter)
    assert await phone.wait_closed() == 4408


async def test_bad_first_message_4400(adapter: AdapterHandle, connect: Connect) -> None:
    phone = await connect(adapter)
    await phone.send({"type": "ping", "nonce": 1})
    assert await phone.wait_closed() == 4400


async def test_protocol_4426(adapter: AdapterHandle, connect: Connect) -> None:
    phone = await connect(adapter)
    await phone.send({"type": "hello", "protocol": 2, "device_id": DEVICE_ID, "device_name": "x", "app_version": "9"})
    assert await phone.wait_closed() == 4426


async def test_binary_1003(adapter: AdapterHandle, connect: Connect) -> None:
    phone = await connect(adapter)
    await phone.hello()
    await phone.ws.send_bytes(b"\x00\x01")
    assert await phone.wait_closed() == 1003


async def test_too_big_1009(adapter: AdapterHandle, connect: Connect) -> None:
    phone = await connect(adapter)
    await phone.hello()
    await phone.ws.send_str(json.dumps({"type": "ping", "nonce": 1, "pad": "x" * 70000}))
    assert await phone.wait_closed() == 1009


async def test_same_device_replaced_4409(adapter: AdapterHandle, connect: Connect) -> None:
    first = await connect(adapter)
    await first.hello()
    second = await connect(adapter)
    await second.hello()
    assert await first.wait_closed() == 4409
    await second.send({"type": "ping", "nonce": 2})
    await second.expect("pong")
    await second.close()


async def test_max_devices_429(adapter: AdapterHandle, connect: Connect, http: aiohttp.ClientSession) -> None:
    phones = []
    for i in range(4):
        p = await connect(adapter)
        await p.hello(device_id=f"device-{i:08d}")
        phones.append(p)
    with pytest.raises(aiohttp.WSServerHandshakeError) as e:
        await connect(adapter)
    assert e.value.status == 429
    for p in phones:
        await p.close()


async def test_unknown_type_and_bad_request(adapter: AdapterHandle, connect: Connect, schemas: Schemas) -> None:
    phone = await connect(adapter)
    await phone.hello()
    await phone.send({"type": "played"})
    err = await phone.expect("error")
    assert err["code"] == "E_UNKNOWN_TYPE" and "turn_id" not in err
    schemas.validate("error", err)
    await phone.ws.send_str("{oops")
    assert (await phone.expect("error"))["code"] == "E_BAD_REQUEST"
    await phone.close()


async def test_queue_overflow_closes_1013() -> None:
    class FakeWs:
        closed = False
        close_code: int | None = None

        async def close(self, code: int, message: bytes) -> None:
            self.closed = True
            self.close_code = code

        async def send_str(self, s: str) -> None:
            await asyncio.sleep(10)

    overflowed: list[DeviceConnection] = []
    import logging

    conn = DeviceConnection(
        FakeWs(),
        logging.getLogger("t"),
        queue_size=2,  # type: ignore[arg-type]
        on_overflow=overflowed.append,
    )
    assert conn.enqueue({"a": 1}) and conn.enqueue({"a": 2})
    assert not conn.enqueue({"a": 3})
    assert overflowed == [conn]
    assert not conn.enqueue({"a": 4})  # closing: nothing more is queued
    await conn.close(1013, "overflow")
    assert conn.ws.close_code == 1013  # type: ignore[attr-defined]


async def test_reconnecting_device_not_capped_by_its_dying_sockets(adapter: AdapterHandle, connect: Connect) -> None:
    hub = adapter.hub
    live = await connect(adapter)
    await live.hello()

    class Dying:  # replaced sockets of the same device, still closing (dead TCP after a Wi-Fi flap)
        device_id = DEVICE_ID

    stale = [Dying() for _ in range(4)]
    hub._sockets.update(stale)  # type: ignore[arg-type]
    try:
        again = await connect(adapter)  # 5 raw sockets, but only 1 device: accepted
        await again.hello()
        assert await live.wait_closed() == 4409
        await again.close()
    finally:
        hub._sockets.difference_update(stale)  # type: ignore[arg-type]


async def test_device_cap_429_has_short_retry_after(
    adapter: AdapterHandle, connect: Connect, http: aiohttp.ClientSession
) -> None:
    phones = []
    for i in range(4):
        p = await connect(adapter)
        await p.hello(device_id=f"device-{i:08d}")
        phones.append(p)
    async with http.get(f"http://127.0.0.1:{adapter.port}/v1/ws", headers=auth_headers()) as r:
        assert r.status == 429
        assert r.headers["Retry-After"] == "5"
    for p in phones:
        await p.close()
