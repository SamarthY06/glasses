"""Identifier helpers (PROTOCOL §2.1)."""

from __future__ import annotations

import os
import re
import secrets
import time

_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_QUESTION_ID_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")


def new_id() -> str:
    """A UUIDv7 string: 48-bit Unix milliseconds, version 7, variant 10, random rest."""
    ms = time.time_ns() // 1_000_000
    rand = int.from_bytes(os.urandom(10), "big")
    value = (ms & ((1 << 48) - 1)) << 80
    value |= 0x7 << 76
    value |= ((rand >> 68) & 0xFFF) << 64  # rand_a, 12 bits
    value |= 0b10 << 62
    value |= rand & ((1 << 62) - 1)  # rand_b, 62 bits
    h = f"{value:032x}"
    return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"


def is_id(s: object) -> bool:
    return isinstance(s, str) and _ID_RE.fullmatch(s) is not None


def is_question_id(s: object) -> bool:
    return isinstance(s, str) and _QUESTION_ID_RE.fullmatch(s) is not None


def new_epoch() -> str:
    """A random 32-hex client epoch, one per adapter process."""
    return secrets.token_hex(16)
