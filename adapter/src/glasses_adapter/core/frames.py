"""Frame files in OpenValet's voice workspace. The path is the join between PUT and ask (PROTOCOL §9.3)."""

from __future__ import annotations

import asyncio
import hashlib
import os
import time
from pathlib import Path
from typing import Literal

from glasses_adapter.core.ids import is_id

PutResult = Literal["created", "same", "conflict"]

_TMP_SUFFIX = ".part"


class FrameStore:
    def __init__(self, directory: Path, keep: int = 20, max_age_s: int = 3600) -> None:
        self.directory = directory
        self.keep = keep
        self.max_age_s = max_age_s
        self._lock = asyncio.Lock()

    def path_for(self, turn_id: str) -> Path:
        if not is_id(turn_id):
            raise ValueError("invalid turn id")
        return self.directory / f"{turn_id}.jpg"

    def exists(self, turn_id: str) -> bool:
        try:
            return self.path_for(turn_id).is_file()
        except (ValueError, OSError):
            return False

    async def put(self, turn_id: str, data: bytes) -> PutResult:
        path = self.path_for(turn_id)
        async with self._lock:
            return await asyncio.to_thread(self._put_sync, path, data)

    def _ensure_dir(self) -> None:
        self.directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        try:
            os.chmod(self.directory, 0o700)
        except OSError:
            pass

    def _put_sync(self, path: Path, data: bytes) -> PutResult:
        self._ensure_dir()
        if path.exists():
            existing = hashlib.sha256(path.read_bytes()).digest()
            return "same" if existing == hashlib.sha256(data).digest() else "conflict"
        tmp = path.with_name(f".{path.stem}.{os.getpid()}.{time.monotonic_ns()}{_TMP_SUFFIX}")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, path)
        except BaseException:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
        return "created"

    async def sweep(self) -> int:
        async with self._lock:
            return await asyncio.to_thread(self._sweep_sync)

    def _sweep_sync(self) -> int:
        if not self.directory.is_dir():
            return 0
        now = time.time()
        frames: list[tuple[float, Path]] = []
        removed = 0
        for entry in self.directory.iterdir():
            try:
                st = entry.stat()
            except OSError:
                continue
            if entry.name.endswith(_TMP_SUFFIX):
                if now - st.st_mtime > 60:
                    removed += _unlink(entry)
                continue
            if entry.suffix == ".jpg" and entry.is_file():
                frames.append((st.st_mtime, entry))
        frames.sort(key=lambda x: x[0], reverse=True)
        for i, (mtime, p) in enumerate(frames):
            if i >= self.keep or now - mtime > self.max_age_s:
                removed += _unlink(p)
        return removed

    def usage(self) -> dict[str, int]:
        """Count and bytes of stored frames (for /v1/status). Small directory, called rarely."""
        count = 0
        size = 0
        if self.directory.is_dir():
            for p in self.directory.glob("*.jpg"):
                try:
                    size += p.stat().st_size
                    count += 1
                except OSError:
                    pass
        return {"frames": count, "bytes": size}


def _unlink(p: Path) -> int:
    try:
        p.unlink()
        return 1
    except OSError:
        return 0
