from __future__ import annotations

import asyncio

import aiohttp

from glasses_adapter.app import AdapterHandle
from tests.helpers import JPEG, TEST_TOKEN, Schemas, auth_headers

TID = "f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d"


def url(h: AdapterHandle, path: str) -> str:
    return f"http://127.0.0.1:{h.port}{path}"


async def test_health_open_and_valid(adapter: AdapterHandle, http: aiohttp.ClientSession, schemas: Schemas) -> None:
    r = await http.get(url(adapter, "/health"))
    assert r.status == 200
    schemas.validate("http_health_response", await r.json())


async def test_every_other_route_needs_token(
    adapter: AdapterHandle, http: aiohttp.ClientSession, schemas: Schemas
) -> None:
    for method, path in [
        ("GET", "/v1/ws"),
        ("PUT", f"/v1/frames/{TID}"),
        ("GET", "/v1/status"),
        ("GET", "/nope"),
    ]:
        r = await http.request(method, url(adapter, path))
        assert r.status == 401, path
        schemas.validate("http_error", await r.json())


async def test_status_snapshot_has_no_token(adapter: AdapterHandle, http: aiohttp.ClientSession) -> None:
    r = await http.get(url(adapter, "/v1/status"), headers=auth_headers())
    assert r.status == 200
    body = await r.text()
    assert TEST_TOKEN not in body
    data = await r.json()
    assert data["backend"]["state"] == "online"


async def test_unknown_route_404_json(adapter: AdapterHandle, http: aiohttp.ClientSession, schemas: Schemas) -> None:
    r = await http.get(url(adapter, "/nope"), headers=auth_headers())
    assert r.status == 404
    schemas.validate("http_error", await r.json())


async def test_origin_forbidden(adapter: AdapterHandle, http: aiohttp.ClientSession) -> None:
    r = await http.get(url(adapter, "/v1/status"), headers={**auth_headers(), "Origin": "http://x"})
    assert r.status == 403


async def test_frame_put_flow(adapter: AdapterHandle, http: aiohttp.ClientSession, schemas: Schemas) -> None:
    h = {**auth_headers(), "Content-Type": "image/jpeg"}
    r = await http.put(url(adapter, f"/v1/frames/{TID}"), data=JPEG, headers=h)
    assert r.status == 201
    body = await r.json()
    schemas.validate("http_frame_put_response", body)
    assert body["bytes"] == len(JPEG)
    assert adapter.frames.path_for(TID).read_bytes() == JPEG
    r = await http.put(url(adapter, f"/v1/frames/{TID}"), data=JPEG, headers=h)
    assert r.status == 200
    r = await http.put(url(adapter, f"/v1/frames/{TID}"), data=JPEG + b"1", headers=h)
    assert r.status == 409 and (await r.json())["error"] == "E_ID_CONFLICT"


async def test_frame_validation(adapter: AdapterHandle, http: aiohttp.ClientSession) -> None:
    h = {**auth_headers(), "Content-Type": "image/jpeg"}
    r = await http.put(url(adapter, "/v1/frames/bad.id"), data=JPEG, headers=h)
    assert r.status == 400
    r = await http.put(url(adapter, f"/v1/frames/{TID}"), data=b"PNG....", headers=h)
    assert r.status == 400
    r = await http.put(
        url(adapter, f"/v1/frames/{TID}"), data=JPEG, headers={**auth_headers(), "Content-Type": "image/png"}
    )
    assert r.status == 415


async def raw_put(port: int, headers: list[str], body: bytes = b"") -> int:
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    head = f"PUT /v1/frames/{TID} HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {TEST_TOKEN}\r\n"
    head += "Content-Type: image/jpeg\r\n" + "".join(h + "\r\n" for h in headers) + "\r\n"
    writer.write(head.encode() + body)
    await writer.drain()
    status_line = await asyncio.wait_for(reader.readline(), 3)
    writer.close()
    return int(status_line.split()[1])


async def test_length_checks_before_body(adapter: AdapterHandle) -> None:
    # 413 is decided from Content-Length alone: no body is sent at all
    assert await raw_put(adapter.port, ["Content-Length: 3000000"]) == 413
    assert await raw_put(adapter.port, ["Transfer-Encoding: chunked"]) == 411


async def test_frame_rate_limit(adapter: AdapterHandle, http: aiohttp.ClientSession) -> None:
    h = {**auth_headers(), "Content-Type": "image/jpeg"}
    statuses = []
    for i in range(62):
        r = await http.put(url(adapter, f"/v1/frames/rate-{i:08d}"), data=JPEG, headers=h)
        statuses.append(r.status)
    assert statuses[:60] == [201] * 60 and statuses[-1] == 429


async def test_auth_lockout(adapter: AdapterHandle, http: aiohttp.ClientSession) -> None:
    for _ in range(10):
        await http.get(url(adapter, "/v1/status"), headers=auth_headers("x" * 43))
    r = await http.get(url(adapter, "/v1/status"), headers=auth_headers())
    assert r.status == 429
    r = await http.get(url(adapter, "/v1/ws"), headers=auth_headers())
    assert r.status == 429
