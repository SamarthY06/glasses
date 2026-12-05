"""The LAN bearer token in ~/.glasses/token (PROTOCOL §10). Unrelated to OpenValet's tokens."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import logging
import os
import re
import secrets
import stat
from collections.abc import Callable
from pathlib import Path

TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")
_log = logging.getLogger("glasses_adapter.auth.token")


class TokenFileError(RuntimeError):
    pass


def generate_token() -> str:
    """32 random bytes, base64url without padding: 43 characters."""
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")


def _ensure_dir(directory: Path) -> None:
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    with contextlib.suppress(OSError):
        os.chmod(directory, 0o700)


def _write_atomic(path: Path, token: str) -> None:
    _ensure_dir(path.parent)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{secrets.token_hex(4)}.tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="ascii") as f:
            f.write(token + "\n")
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except BaseException:
        with contextlib.suppress(OSError):
            os.unlink(tmp)
        raise


def read_token(path: Path) -> str:
    """Read and validate the token file. Refuses group/world-accessible files."""
    st = path.stat()
    if st.st_mode & (stat.S_IRWXG | stat.S_IRWXO):
        raise TokenFileError(f"{path} is readable by other users; run: chmod 600 {path}")
    token = path.read_text(encoding="ascii").strip()
    if not TOKEN_RE.fullmatch(token):
        raise TokenFileError(
            f"{path} does not hold a valid Glasses token; rotate it with: glasses-adapter pair --rotate"
        )
    return token


def load_or_create_token(path: Path, override: str | None = None) -> str:
    if override:
        return override
    if path.exists():
        return read_token(path)
    token = generate_token()
    _write_atomic(path, token)
    _log.info("auth.token_created", extra={"path": str(path)})
    return token


def rotate_token(path: Path) -> str:
    token = generate_token()
    _write_atomic(path, token)
    _log.info("auth.token_rotated", extra={"path": str(path)})
    return token


def _stamp(path: Path) -> tuple[int, int, int] | None:
    try:
        st = path.stat()
    except OSError:
        return None
    return (st.st_mtime_ns, st.st_size, st.st_ino)


def watch_token(path: Path, on_change: Callable[[str], None], interval_s: float = 1.0) -> asyncio.Task[None]:
    """Poll the token file; call on_change(new_token) once per change to a valid, different token."""

    async def run() -> None:
        last_stamp = _stamp(path)
        try:
            current: str | None = await asyncio.to_thread(read_token, path)
        except (OSError, TokenFileError):
            current = None
        while True:
            await asyncio.sleep(interval_s)
            stamp = _stamp(path)
            if stamp == last_stamp:
                continue
            last_stamp = stamp
            try:
                token = await asyncio.to_thread(read_token, path)
            except (OSError, TokenFileError) as e:
                _log.warning("auth.token_unreadable", extra={"error": type(e).__name__})
                continue
            if token != current:
                current = token
                try:
                    on_change(token)
                except Exception:
                    _log.exception("auth.token_change_handler_failed")

    return asyncio.get_running_loop().create_task(run(), name="glasses-token-watch")
