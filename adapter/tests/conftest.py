from __future__ import annotations

import dataclasses
import os
import secrets
import shutil
import tempfile
from collections.abc import AsyncIterator, Awaitable, Callable, Iterator
from pathlib import Path
from typing import Any

import aiohttp
import pytest

from glasses_adapter.app import AdapterHandle, start_adapter
from glasses_adapter.config import Config
from glasses_adapter.core.ports import BackendState
from glasses_adapter.devtools.fake_agentd import FakeAgentd
from tests.helpers import TEST_TOKEN, Phone, Schemas, auth_headers, eventually


@pytest.fixture(scope="session")
def schemas() -> Schemas:
    return Schemas()


@pytest.fixture
def short_dir() -> Iterator[Path]:
    # macOS limits unix socket paths to 104 bytes, so keep the directory short
    d = Path(tempfile.mkdtemp(prefix="glasses-", dir="/tmp"))
    try:
        yield d
    finally:
        shutil.rmtree(d, ignore_errors=True)


@pytest.fixture
def mac_home(short_dir: Path) -> Path:
    home = short_dir / "mh"
    (home / "run").mkdir(parents=True, mode=0o700)
    (home / "workspace").mkdir(parents=True)
    return home


def write_voice_token(mac_home: Path, token: str) -> None:
    path = mac_home / "run" / "voice-token"
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(token + "\n")


@pytest.fixture
async def fake_agentd(mac_home: Path) -> AsyncIterator[FakeAgentd]:
    token = secrets.token_hex(32)
    write_voice_token(mac_home, token)
    fake = FakeAgentd(mac_home / "run" / "agent.sock", token)
    fake.voice_grace_s = 0.5
    fake.confirm_window_s = 3.0
    await fake.start()
    try:
        yield fake
    finally:
        await fake.stop()


@pytest.fixture
def make_cfg(mac_home: Path, short_dir: Path) -> Callable[..., Config]:
    def make(**overrides: Any) -> Config:
        cfg = Config(
            host="127.0.0.1",
            port=0,
            glasses_home=short_dir / "glasses",
            token_override=TEST_TOKEN,
            mac_home=mac_home,
            agent_socket=mac_home / "run" / "agent.sock",
            frames_dir=mac_home / "workspace" / "glasses" / "frames",
            fresh_session=False,
            soft_timeout_ms=2000,
            turn_timeout_ms=10000,
            log_level="debug",
            backend_wait_s=0.5,
            frame_grace_s=0.5,
            backend_drop_s=0.6,
            hello_timeout_s=0.5,
            idle_timeout_s=5.0,
            heartbeat_s=5.0,
            agent_backoff=(0.05, 0.1, 0.2),
            agent_mismatch_retry_s=0.5,
            sweep_interval_s=3600,
            token_watch_interval_s=0.05,
        )
        return dataclasses.replace(cfg, **overrides)

    return make


@pytest.fixture
async def adapter(make_cfg: Callable[..., Config], fake_agentd: FakeAgentd) -> AsyncIterator[AdapterHandle]:
    handle = await start_adapter(make_cfg())
    try:
        await eventually(lambda: handle.agent.state.state is BackendState.ONLINE)
        yield handle
    finally:
        await handle.stop("test")


@pytest.fixture
async def http() -> AsyncIterator[aiohttp.ClientSession]:
    async with aiohttp.ClientSession() as s:
        yield s


@pytest.fixture
def connect(http: aiohttp.ClientSession) -> Callable[..., Awaitable[Phone]]:
    async def do(handle: AdapterHandle, token: str = TEST_TOKEN) -> Phone:
        ws = await http.ws_connect(f"http://127.0.0.1:{handle.port}/v1/ws", headers=auth_headers(token))
        return Phone(http, ws)

    return do
