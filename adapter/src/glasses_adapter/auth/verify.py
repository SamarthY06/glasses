"""Strict bearer parsing and constant-time token comparison."""

from __future__ import annotations

import hashlib
import hmac
import re

_BEARER = re.compile(r"^Bearer ([A-Za-z0-9_\-.~+/]+=*)$")


def extract_bearer(header: str | None) -> str | None:
    if not header or len(header) > 512:
        return None
    m = _BEARER.fullmatch(header.strip())
    return m.group(1) if m else None


def verify_token(presented: str | None, expected: str) -> bool:
    if not presented or not expected:
        return False
    a = hashlib.sha256(presented.encode("utf-8")).digest()
    b = hashlib.sha256(expected.encode("utf-8")).digest()
    return hmac.compare_digest(a, b)
