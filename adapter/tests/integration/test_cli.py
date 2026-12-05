from __future__ import annotations

import asyncio
import os
import signal
import sys
from pathlib import Path

import aiohttp

from tests.helpers import TEST_TOKEN, auth_headers


async def test_serve_logs_listening_and_exits_on_sigterm(short_dir: Path) -> None:
    mac_home = short_dir / "mh"
    (mac_home / "run").mkdir(parents=True)
    env = {
        **os.environ,
        "HOME": str(short_dir),
        "GLASSES_PORT": "0",
        "GLASSES_HOST": "127.0.0.1",
        "GLASSES_HOME": str(short_dir / "glasses"),
        "GLASSES_TOKEN": TEST_TOKEN,
        "MAC_HOME": str(mac_home),
        "GLASSES_LOG_LEVEL": "info",
    }
    proc = await asyncio.create_subprocess_exec(
        sys.executable,
        "-m",
        "glasses_adapter",
        "serve",
        env=env,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    assert proc.stderr is not None and proc.stdout is not None
    port = None
    lines: list[str] = []
    try:
        while port is None:
            line = (await asyncio.wait_for(proc.stderr.readline(), 10)).decode()
            assert line, "".join(lines)
            lines.append(line)
            if '"msg": "http.listening"' in line:
                import json

                port = json.loads(line)["port"]
        async with aiohttp.ClientSession() as s:
            r = await s.get(f"http://127.0.0.1:{port}/health")
            assert r.status == 200
            r = await s.get(f"http://127.0.0.1:{port}/v1/status", headers=auth_headers())
            assert (await r.json())["backend"]["state"] == "offline"
        proc.send_signal(signal.SIGTERM)
        code = await asyncio.wait_for(proc.wait(), 3)
        assert code == 0
        out = await proc.stdout.read()
        assert out == b""
        rest = (await proc.stderr.read()).decode()
        assert TEST_TOKEN not in "".join(lines) + rest
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()


async def test_port_in_use_exits_2(short_dir: Path) -> None:
    server = await asyncio.start_server(lambda r, w: None, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    env = {
        **os.environ,
        "HOME": str(short_dir),
        "GLASSES_PORT": str(port),
        "GLASSES_HOST": "127.0.0.1",
        "GLASSES_HOME": str(short_dir / "glasses"),
        "GLASSES_TOKEN": TEST_TOKEN,
        "MAC_HOME": str(short_dir / "mh"),
    }
    proc = await asyncio.create_subprocess_exec(
        sys.executable,
        "-m",
        "glasses_adapter",
        "serve",
        env=env,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        code = await asyncio.wait_for(proc.wait(), 10)
        assert code == 2
        err = (await proc.stderr.read()).decode() if proc.stderr else ""
        assert "lsof" in err
    finally:
        server.close()


async def test_bad_config_exits_2(short_dir: Path) -> None:
    env = {**os.environ, "GLASSES_PORT": "nope", "GLASSES_LOG_LEVEL": "loud"}
    proc = await asyncio.create_subprocess_exec(
        sys.executable,
        "-m",
        "glasses_adapter",
        "serve",
        env=env,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    _, err = await asyncio.wait_for(proc.communicate(), 10)
    assert proc.returncode == 2
    assert b"GLASSES_PORT" in err and b"GLASSES_LOG_LEVEL" in err


async def test_fake_agentd_cli_demo(short_dir: Path) -> None:
    sock = short_dir / "f.sock"
    token_file = short_dir / "tok"
    proc = await asyncio.create_subprocess_exec(
        sys.executable,
        "-m",
        "glasses_adapter",
        "fake-agentd",
        "--socket",
        str(sock),
        "--token-file",
        str(token_file),
        "--script",
        "demo",
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        for _ in range(200):
            if sock.exists() and token_file.exists():
                break
            await asyncio.sleep(0.05)
        assert sock.exists() and len(token_file.read_text().strip()) == 64
        assert oct(token_file.stat().st_mode & 0o777) == "0o600"
    finally:
        proc.send_signal(signal.SIGINT)
        await asyncio.wait_for(proc.wait(), 5)
