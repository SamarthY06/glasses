"""Shared test helpers: schema validation, a scripted phone, waiting utilities."""

from __future__ import annotations

import asyncio
import json
from collections.abc import Callable
from pathlib import Path
from typing import Any

import aiohttp
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

SCHEMAS_DIR = Path(__file__).resolve().parents[2] / "protocol" / "schemas"
TEST_TOKEN = "tEsT_tOkEn-0123456789abcdefghijklmnopqrstuv"  # 43 chars, base64url
DEVICE_ID = "6f1c2a8e-3b7d-4c51-9a0e-2d4f8b6c1e90"
JPEG = b"\xff\xd8\xff\xe0" + b"\x00\x10JFIF" + bytes(range(256)) * 4 + b"\xff\xd9"


class Schemas:
    def __init__(self) -> None:
        self.raw: dict[str, dict[str, Any]] = {}
        resources = []
        for p in sorted(SCHEMAS_DIR.glob("*.schema.json")):
            doc = json.loads(p.read_text())
            name = p.name.removesuffix(".schema.json")
            self.raw[name] = doc
            resources.append((doc["$id"], Resource.from_contents(doc)))
        self.registry: Registry[Any] = Registry().with_resources(resources)

    def validator(self, name: str) -> Draft202012Validator:
        return Draft202012Validator(self.raw[name], registry=self.registry)

    def validate(self, name: str, instance: Any) -> None:
        self.validator(name).validate(instance)

    def is_valid(self, name: str, instance: Any) -> bool:
        return self.validator(name).is_valid(instance)

    def examples(self, name: str) -> list[Any]:
        return list(self.raw[name].get("examples", []))


async def eventually(pred: Callable[[], bool], timeout: float = 3.0, interval: float = 0.01) -> None:
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while not pred():
        if loop.time() > deadline:
            raise AssertionError("condition not met in time")
        await asyncio.sleep(interval)


def auth_headers(token: str = TEST_TOKEN) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


class Phone:
    """A scripted phone over a real WebSocket."""

    def __init__(self, session: aiohttp.ClientSession, ws: aiohttp.ClientWebSocketResponse) -> None:
        self.session = session
        self.ws = ws
        self.seen: list[dict[str, Any]] = []
        self._buffer: list[dict[str, Any]] = []

    async def send(self, obj: dict[str, Any]) -> None:
        await self.ws.send_str(json.dumps(obj))

    async def hello(self, device_id: str = DEVICE_ID, resume: dict[str, Any] | None = None) -> dict[str, Any]:
        msg: dict[str, Any] = {
            "type": "hello",
            "protocol": 1,
            "device_id": device_id,
            "device_name": "Test Phone",
            "app_version": "0.1.0",
        }
        if resume is not None:
            msg["resume"] = resume
        await self.send(msg)
        return await self.expect("welcome")

    async def recv(self, timeout: float = 3.0) -> dict[str, Any]:
        if self._buffer:
            return self._buffer.pop(0)
        msg = await self.ws.receive(timeout=timeout)
        if msg.type != aiohttp.WSMsgType.TEXT:
            raise ConnectionError(f"socket closed: {msg.type} {self.ws.close_code}")
        obj = json.loads(msg.data)
        self.seen.append(obj)
        return obj

    async def expect(self, mtype: str, timeout: float = 3.0, **fields: Any) -> dict[str, Any]:
        """Next message of this type (and fields); earlier other messages stay buffered in `seen`."""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        skipped: list[dict[str, Any]] = []
        try:
            while True:
                remaining = deadline - loop.time()
                if remaining <= 0:
                    raise AssertionError(f"no {mtype} {fields} within {timeout}s; got {[m['type'] for m in skipped]}")
                obj = await self.recv(remaining)
                if obj.get("type") == mtype and all(obj.get(k) == v for k, v in fields.items()):
                    return obj
                skipped.append(obj)
        finally:
            self._buffer = skipped + self._buffer

    async def collect_turn(self, turn_id: str, timeout: float = 5.0) -> list[dict[str, Any]]:
        """Messages for one turn up to and including its terminal reply/error."""
        out: list[dict[str, Any]] = []
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        while True:
            obj = await self.recv(max(0.01, deadline - loop.time()))
            if obj.get("turn_id") == turn_id:
                out.append(obj)
                if obj["type"] in ("reply", "error"):
                    return out

    async def wait_closed(self, timeout: float = 3.0) -> int | None:
        while True:
            msg = await self.ws.receive(timeout=timeout)
            if msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.CLOSING):
                return self.ws.close_code
            if msg.type == aiohttp.WSMsgType.ERROR:
                return self.ws.close_code

    async def close(self) -> None:
        await self.ws.close()
