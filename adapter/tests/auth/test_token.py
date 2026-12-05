from __future__ import annotations

import asyncio
import os
import stat
from pathlib import Path

import pytest

from glasses_adapter.auth.token import (
    TOKEN_RE,
    TokenFileError,
    generate_token,
    load_or_create_token,
    rotate_token,
    watch_token,
)


def test_generate() -> None:
    t = generate_token()
    assert TOKEN_RE.fullmatch(t) and len(t) == 43 and t != generate_token()


def test_create_load_and_permissions(tmp_path: Path) -> None:
    path = tmp_path / "glasses" / "token"
    t = load_or_create_token(path)
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert stat.S_IMODE(path.parent.stat().st_mode) == 0o700
    assert load_or_create_token(path) == t
    assert load_or_create_token(path, override="o" * 43) == "o" * 43


def test_refuses_world_readable(tmp_path: Path) -> None:
    path = tmp_path / "token"
    load_or_create_token(path)
    os.chmod(path, 0o644)
    with pytest.raises(TokenFileError):
        load_or_create_token(path)


def test_refuses_garbage(tmp_path: Path) -> None:
    path = tmp_path / "token"
    fd = os.open(path, os.O_WRONLY | os.O_CREAT, 0o600)
    os.write(fd, b"not a token")
    os.close(fd)
    with pytest.raises(TokenFileError):
        load_or_create_token(path)


async def test_rotate_and_watch_fires_once(tmp_path: Path) -> None:
    path = tmp_path / "token"
    first = load_or_create_token(path)
    changes: list[str] = []
    task = watch_token(path, changes.append, interval_s=0.02)
    try:
        await asyncio.sleep(0.06)
        assert changes == []
        new = rotate_token(path)
        assert new != first
        for _ in range(50):
            if changes:
                break
            await asyncio.sleep(0.02)
        await asyncio.sleep(0.1)
        assert changes == [new]
    finally:
        task.cancel()
