from __future__ import annotations

import asyncio
import json
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

import pytest

from glasses_adapter.agent.link import AgentClosed, AgentLink
from glasses_adapter.core.ports import AgentCallError

ServerFn = Callable[[asyncio.StreamReader, asyncio.StreamWriter], Awaitable[None]]


async def serve(path: Path, fn: ServerFn) -> asyncio.base_events.Server:
    return await asyncio.start_unix_server(fn, path=str(path), limit=4 << 20)


async def test_ids_responses_and_event_order(short_dir: Path) -> None:
    sock = short_dir / "a.sock"
    seen: list[dict[str, Any]] = []

    async def handler(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
        while line := await r.readline():
            req = json.loads(line)
            w.write(json.dumps({"ev": "text", "conv": "voice:local", "boot": "b", "seq": req["id"]}).encode() + b"\n")
            if req["op"] == "fail":
                w.write(json.dumps({"id": req["id"], "ok": False, "code": "busy", "error": "nope"}).encode() + b"\n")
            else:
                w.write(json.dumps({"id": req["id"], "ok": True, "data": {"echo": req["op"]}}).encode() + b"\n")
            await w.drain()

    server = await serve(sock, handler)
    link = await AgentLink.open(sock, seen.append)
    r1, r2 = await asyncio.gather(link.call({"op": "a"}), link.call({"op": "b"}))
    assert r1 == {"echo": "a"} and r2 == {"echo": "b"}
    with pytest.raises(AgentCallError) as e:
        await link.call({"op": "fail"})
    assert e.value.code == "busy"
    assert [s["seq"] for s in seen] == [1, 2, 3]
    await link.close()
    server.close()


async def test_eof_fails_pending_calls(short_dir: Path) -> None:
    sock = short_dir / "b.sock"

    async def handler(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
        await r.readline()
        w.close()

    server = await serve(sock, handler)
    link = await AgentLink.open(sock, lambda _: None)
    with pytest.raises(AgentClosed):
        await link.call({"op": "x"})
    await asyncio.wait_for(link.wait_closed(), 1)
    with pytest.raises(AgentClosed):
        await link.call({"op": "y"})
    server.close()


async def test_oversized_line_closes(short_dir: Path) -> None:
    sock = short_dir / "c.sock"

    async def handler(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
        await r.readline()
        w.write(b'{"ev":"text","pad":"' + b"x" * (1 << 20) + b'"}\n')
        await w.drain()
        await asyncio.sleep(1)

    server = await serve(sock, handler)
    link = await AgentLink.open(sock, lambda _: None)
    with pytest.raises(AgentClosed):
        await link.call({"op": "x"}, timeout_s=2)
    assert link.close_reason == "line over 1 MiB"
    server.close()


async def test_timeout(short_dir: Path) -> None:
    sock = short_dir / "d.sock"

    async def handler(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
        await r.readline()
        await asyncio.sleep(1)

    server = await serve(sock, handler)
    link = await AgentLink.open(sock, lambda _: None)
    with pytest.raises(TimeoutError):
        await link.call({"op": "x"}, timeout_s=0.05)
    await link.close()
    server.close()


async def test_frame_level_error_keeps_reason(short_dir: Path) -> None:
    sock = short_dir / "e.sock"

    async def handler(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
        await r.readline()
        w.write(b'{"id":null,"ok":false,"code":"slow_client","error":"slow"}\n')
        await w.drain()
        w.close()

    server = await serve(sock, handler)
    link = await AgentLink.open(sock, lambda _: None)
    with pytest.raises(AgentClosed):
        await link.call({"op": "x"})
    assert link.close_reason == "slow_client"
    server.close()
