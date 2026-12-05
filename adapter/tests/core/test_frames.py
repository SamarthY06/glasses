from __future__ import annotations

import os
import stat
import time
from pathlib import Path

import pytest

from glasses_adapter.core.frames import FrameStore
from tests.helpers import JPEG

TID = "f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d"


async def test_put_same_conflict(tmp_path: Path) -> None:
    store = FrameStore(tmp_path / "frames")
    assert not store.exists(TID)
    assert await store.put(TID, JPEG) == "created"
    assert store.exists(TID)
    assert await store.put(TID, JPEG) == "same"
    assert await store.put(TID, JPEG + b"x") == "conflict"
    p = store.path_for(TID)
    assert p.read_bytes() == JPEG
    assert stat.S_IMODE(p.stat().st_mode) == 0o600
    assert stat.S_IMODE((tmp_path / "frames").stat().st_mode) == 0o700
    assert [x.name for x in (tmp_path / "frames").iterdir()] == [f"{TID}.jpg"]  # no temp files left


def test_path_rejects_bad_ids(tmp_path: Path) -> None:
    store = FrameStore(tmp_path)
    with pytest.raises(ValueError):
        store.path_for("../../etc/passwd")
    assert not store.exists("../x")


async def test_sweep_keeps_newest_and_drops_old(tmp_path: Path) -> None:
    store = FrameStore(tmp_path / "f", keep=20, max_age_s=3600)
    now = time.time()
    for i in range(25):
        tid = f"frame-{i:04d}xx"
        await store.put(tid, JPEG)
        os.utime(store.path_for(tid), (now - 100 + i, now - 100 + i))
    old = "frame-old-0001"
    await store.put(old, JPEG)
    os.utime(store.path_for(old), (now - 7200, now - 7200))
    removed = await store.sweep()
    assert removed == 6
    left = sorted(p.name for p in (tmp_path / "f").glob("*.jpg"))
    assert len(left) == 20 and left[0] == "frame-0005xx.jpg"
    assert store.usage()["frames"] == 20


async def test_sweep_missing_dir(tmp_path: Path) -> None:
    assert await FrameStore(tmp_path / "none").sweep() == 0
