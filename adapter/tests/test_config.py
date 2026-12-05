from __future__ import annotations

from pathlib import Path

import pytest

from glasses_adapter.config import Config, ConfigError, load_config, redacted


def test_defaults_from_home() -> None:
    cfg = load_config({"HOME": "/Users/test"})
    assert cfg.port == 7717 and cfg.host == "0.0.0.0"
    assert cfg.glasses_home == Path("/Users/test/.glasses")
    assert cfg.mac_home == Path("/Users/test/.mac-agent")
    assert cfg.agent_socket == Path("/Users/test/.mac-agent/run/agent.sock")
    assert cfg.frames_dir == Path("/Users/test/.mac-agent/workspace/glasses/frames")
    assert cfg.agent_token_file is None and cfg.agent_api == "1.3" and cfg.fresh_session
    assert cfg.token_path == Path("/Users/test/.glasses/token")
    assert cfg.state_file == Path("/Users/test/.glasses/state.json")
    assert cfg.limits()["confirm_window_ms"] == 10000


def test_overrides() -> None:
    cfg = load_config(
        {
            "HOME": "/h",
            "GLASSES_PORT": "0",
            "MAC_HOME": "/m",
            "GLASSES_AGENT_SOCKET": "/tmp/a.sock",
            "GLASSES_AGENT_TOKEN_FILE": "~/tok",
            "GLASSES_FRAMES_DIR": "/f",
            "GLASSES_FRESH_SESSION": "0",
            "GLASSES_SOFT_TIMEOUT_MS": "500",
            "GLASSES_TURN_TIMEOUT_MS": "60000",
            "GLASSES_LOG_LEVEL": "DEBUG",
            "GLASSES_TOKEN": "t" * 43,
        }
    )
    assert cfg.port == 0 and cfg.mac_home == Path("/m") and cfg.agent_socket == Path("/tmp/a.sock")
    assert cfg.agent_token_file is not None and cfg.agent_token_file.name == "tok"
    assert not cfg.fresh_session and cfg.soft_timeout_ms == 500 and cfg.log_level == "debug"
    assert cfg.token_override == "t" * 43


def test_every_bad_variable_listed_once() -> None:
    with pytest.raises(ConfigError) as e:
        load_config(
            {
                "GLASSES_PORT": "x",
                "GLASSES_LOG_LEVEL": "loud",
                "GLASSES_AGENT_API": "v1",
                "GLASSES_TOKEN": "short",
                "GLASSES_SOFT_TIMEOUT_MS": "1",
            }
        )
    msg = str(e.value)
    for name in (
        "GLASSES_PORT",
        "GLASSES_LOG_LEVEL",
        "GLASSES_AGENT_API",
        "GLASSES_TOKEN",
        "GLASSES_SOFT_TIMEOUT_MS",
    ):
        assert name in msg
    assert "short" not in msg  # the token value is never echoed


def test_redacted_hides_token() -> None:
    out = redacted(Config(token_override="s" * 43))
    assert out["token_override"] == "<set>"
    assert "s" * 43 not in str(out)
