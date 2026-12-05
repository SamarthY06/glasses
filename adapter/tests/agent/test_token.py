from __future__ import annotations

import json
from pathlib import Path

from glasses_adapter.agent.token import read_voice_token

TOKEN = "a" * 64


def test_voice_token_file(tmp_path: Path) -> None:
    (tmp_path / "run").mkdir()
    (tmp_path / "run" / "voice-token").write_text(TOKEN + "\n")
    assert read_voice_token(tmp_path, None) == TOKEN


def test_dev_tokens_fallback(tmp_path: Path) -> None:
    (tmp_path / "run").mkdir()
    (tmp_path / "run" / "dev-tokens.json").write_text(json.dumps({"app": "b" * 64, "voice": TOKEN}))
    assert read_voice_token(tmp_path, None) == TOKEN


def test_missing_and_short(tmp_path: Path) -> None:
    assert read_voice_token(tmp_path, None) is None
    (tmp_path / "run").mkdir()
    (tmp_path / "run" / "voice-token").write_text("short")
    assert read_voice_token(tmp_path, None) is None


def test_override_only(tmp_path: Path) -> None:
    (tmp_path / "run").mkdir()
    (tmp_path / "run" / "voice-token").write_text(TOKEN)
    override = tmp_path / "fake-token"
    assert read_voice_token(tmp_path, override) is None  # never falls back to the real token
    override.write_text("c" * 40)
    assert read_voice_token(tmp_path, override) == "c" * 40
    override.write_text(json.dumps({"voice": TOKEN}))
    assert read_voice_token(tmp_path, override) == TOKEN
