"""Discovery of OpenValet's voice token. Re-read at every connect attempt; the value is never logged."""

from __future__ import annotations

import json
from pathlib import Path

MIN_TOKEN_CHARS = 32


def _read_token_file(path: Path) -> str | None:
    try:
        raw = path.read_text(encoding="utf-8").strip()
    except (OSError, UnicodeDecodeError):
        return None
    if raw.startswith("{"):
        try:
            data = json.loads(raw)
        except ValueError:
            return None
        value = data.get("voice") if isinstance(data, dict) else None
        raw = value.strip() if isinstance(value, str) else ""
    if len(raw) < MIN_TOKEN_CHARS or any(c.isspace() for c in raw):
        return None
    return raw


def read_voice_token(mac_home: Path, override: Path | None) -> str | None:
    """The voice token, never logged.

    With `override` (a plain token, or JSON with a "voice" key) only that file is used, so a fake agentd
    never receives the real token. Otherwise run/voice-token, then run/dev-tokens.json["voice"].
    """
    if override is not None:
        return _read_token_file(override)
    for candidate in (mac_home / "run" / "voice-token", mac_home / "run" / "dev-tokens.json"):
        token = _read_token_file(candidate)
        if token is not None:
            return token
    return None
