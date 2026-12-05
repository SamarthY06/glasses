from __future__ import annotations

import json
import logging

import pytest

from glasses_adapter.log import get_logger, recent, redact_text, setup_logging

TOKEN43 = "Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o"
HEX64 = "ab" * 32


def test_redact_text() -> None:
    assert TOKEN43 not in redact_text(f"token is {TOKEN43}")
    assert HEX64 not in redact_text(f"voice {HEX64} end")
    assert "Bearer [redacted]" in redact_text("Authorization: Bearer abc.def")
    assert redact_text("turn f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d ok").endswith("ok")
    assert len(redact_text("x" * 1000)) < 400


def test_json_lines_on_stderr_only(capsys: pytest.CaptureFixture[str]) -> None:
    setup_logging("info")
    log = get_logger("test")
    log.info(
        "hello.event",
        extra={
            "token": TOKEN43,
            "authorization": "Bearer x",
            "device_id": "d1",
            "nested": {"secret": "s", "note": f"has {HEX64}"},
        },
    )
    log.debug("hidden.debug")
    out, err = capsys.readouterr()
    assert out == ""
    lines = [json.loads(line) for line in err.strip().splitlines()]
    assert len(lines) == 1
    rec = lines[0]
    assert rec["msg"] == "hello.event" and rec["level"] == "info" and rec["device_id"] == "d1"
    assert rec["token"] == "[redacted]" and rec["authorization"] == "[redacted]"
    assert rec["nested"]["secret"] == "[redacted]" and HEX64 not in rec["nested"]["note"]
    assert TOKEN43 not in err
    assert recent()[-1]["msg"] == "hello.event"


def test_exception_is_one_line(capsys: pytest.CaptureFixture[str]) -> None:
    setup_logging("info")
    try:
        raise ValueError(f"bad {TOKEN43}")
    except ValueError:
        get_logger("test").exception("boom")
    err = capsys.readouterr().err
    assert len(err.strip().splitlines()) == 1 and TOKEN43 not in err
    logging.getLogger("glasses_adapter").handlers.clear()
