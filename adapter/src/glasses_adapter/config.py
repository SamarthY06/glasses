"""Configuration. The only module that reads os.environ (PLAN §5.9)."""

from __future__ import annotations

import os
import re
from collections.abc import Mapping
from dataclasses import asdict, dataclass, field
from pathlib import Path

_LEVELS = ("debug", "info", "warning", "error")
_TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{32,128}$")
_API_RE = re.compile(r"^\d+\.\d+$")


class ConfigError(ValueError):
    """One readable message listing every bad variable."""


@dataclass(frozen=True)
class Config:
    host: str = "0.0.0.0"
    port: int = 7717
    glasses_home: Path = field(default_factory=lambda: Path.home() / ".glasses")
    token_override: str | None = None
    mac_home: Path = field(default_factory=lambda: Path.home() / ".mac-agent")
    agent_socket: Path = field(default_factory=lambda: Path.home() / ".mac-agent" / "run" / "agent.sock")
    agent_token_file: Path | None = None
    agent_api: str = "1.3"
    frames_dir: Path = field(default_factory=lambda: Path.home() / ".mac-agent" / "workspace" / "glasses" / "frames")
    fresh_session: bool = True
    soft_timeout_ms: int = 15000
    turn_timeout_ms: int = 300000
    log_level: str = "info"
    # fixed by the protocol (PROTOCOL §7); fields so tests can shorten them
    confirm_window_ms: int = 10000
    backend_wait_s: float = 2.0
    frame_grace_s: float = 5.0
    backend_drop_s: float = 10.0
    hello_timeout_s: float = 5.0
    idle_timeout_s: float = 45.0
    heartbeat_s: float = 20.0
    max_devices: int = 4
    max_ws_message_bytes: int = 65536
    max_frame_bytes: int = 2 * 1024 * 1024
    max_ask_text_chars: int = 2000
    send_queue_size: int = 256
    replay_max_items: int = 500
    replay_max_age_s: float = 600.0
    agent_backoff: tuple[float, ...] = (0.2, 0.5, 1.0, 2.0, 4.0, 8.0, 10.0)
    agent_mismatch_retry_s: float = 60.0
    sweep_interval_s: float = 300.0
    token_watch_interval_s: float = 1.0
    shutdown_grace_s: float = 2.0

    @property
    def token_path(self) -> Path:
        return self.glasses_home / "token"

    @property
    def state_file(self) -> Path:
        return self.glasses_home / "state.json"

    def limits(self) -> dict[str, int]:
        return {
            "max_ws_message_bytes": self.max_ws_message_bytes,
            "max_frame_bytes": self.max_frame_bytes,
            "max_ask_text_chars": self.max_ask_text_chars,
            "soft_timeout_ms": self.soft_timeout_ms,
            "turn_timeout_ms": self.turn_timeout_ms,
            "confirm_window_ms": self.confirm_window_ms,
        }


def _path(value: str) -> Path:
    return Path(os.path.expandvars(value)).expanduser()


def load_config(env: Mapping[str, str] | None = None) -> Config:
    e = os.environ if env is None else env
    errors: list[str] = []

    def get(name: str) -> str | None:
        v = e.get(name)
        return v.strip() if v is not None and v.strip() != "" else None

    def as_int(name: str, default: int, lo: int, hi: int) -> int:
        raw = get(name)
        if raw is None:
            return default
        try:
            v = int(raw)
        except ValueError:
            errors.append(f"{name}={raw!r} is not an integer")
            return default
        if not lo <= v <= hi:
            errors.append(f"{name}={v} must be between {lo} and {hi}")
            return default
        return v

    home_raw = get("HOME")
    home = _path(home_raw) if home_raw else Path.home()
    host = get("GLASSES_HOST") or "0.0.0.0"
    port = as_int("GLASSES_PORT", 7717, 0, 65535)
    glasses_home = _path(get("GLASSES_HOME") or str(home / ".glasses"))
    token_override = get("GLASSES_TOKEN")
    if token_override is not None and not _TOKEN_RE.fullmatch(token_override):
        errors.append("GLASSES_TOKEN must be 32 to 128 base64url characters")
        token_override = None
    mac_home = _path(get("MAC_HOME") or str(home / ".mac-agent"))
    socket_raw = get("GLASSES_AGENT_SOCKET")
    agent_socket = _path(socket_raw) if socket_raw else mac_home / "run" / "agent.sock"
    if len(str(agent_socket).encode()) > 103:
        errors.append("GLASSES_AGENT_SOCKET path is longer than macOS allows for a unix socket (103 bytes)")
    token_file_raw = get("GLASSES_AGENT_TOKEN_FILE")
    agent_token_file = _path(token_file_raw) if token_file_raw else None
    agent_api = get("GLASSES_AGENT_API") or "1.3"
    if not _API_RE.fullmatch(agent_api):
        errors.append(f"GLASSES_AGENT_API={agent_api!r} must look like 1.3")
    frames_raw = get("GLASSES_FRAMES_DIR")
    frames_dir = _path(frames_raw) if frames_raw else mac_home / "workspace" / "glasses" / "frames"
    fresh_raw = (get("GLASSES_FRESH_SESSION") or "1").lower()
    if fresh_raw not in ("0", "1", "true", "false", "yes", "no"):
        errors.append(f"GLASSES_FRESH_SESSION={fresh_raw!r} must be 0 or 1")
    fresh_session = fresh_raw in ("1", "true", "yes")
    soft = as_int("GLASSES_SOFT_TIMEOUT_MS", 15000, 100, 600_000)
    turn = as_int("GLASSES_TURN_TIMEOUT_MS", 300000, 1000, 3_600_000)
    level = (get("GLASSES_LOG_LEVEL") or "info").lower()
    if level not in _LEVELS:
        errors.append(f"GLASSES_LOG_LEVEL={level!r} must be one of {', '.join(_LEVELS)}")
        level = "info"
    if errors:
        raise ConfigError("Invalid Glasses Adapter configuration:\n  - " + "\n  - ".join(errors))
    return Config(
        host=host,
        port=port,
        glasses_home=glasses_home,
        token_override=token_override,
        mac_home=mac_home,
        agent_socket=agent_socket,
        agent_token_file=agent_token_file,
        agent_api=agent_api,
        frames_dir=frames_dir,
        fresh_session=fresh_session,
        soft_timeout_ms=soft,
        turn_timeout_ms=turn,
        log_level=level,
    )


def redacted(cfg: Config) -> dict[str, object]:
    """Config for logs: paths as strings, secrets replaced."""
    out: dict[str, object] = {}
    for k, v in asdict(cfg).items():
        if k == "token_override":
            out[k] = "<set>" if v else None
        elif isinstance(v, Path):
            out[k] = str(v)
        elif isinstance(v, tuple):
            out[k] = list(v)
        else:
            out[k] = v
    return out
