from __future__ import annotations

import json

import pytest

from glasses_adapter.core import wire
from glasses_adapter.core.ports import BackendInfo, BackendState
from tests.helpers import Schemas

CLIENT = ["hello", "ask", "cancel", "answer", "reset", "ping"]
SERVER = [
    "welcome",
    "ack",
    "status",
    "speak",
    "confirm",
    "confirm_closed",
    "reply",
    "error",
    "pong",
    "backend_state",
]
TID = "f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
LIMITS = {
    "max_ws_message_bytes": 65536,
    "max_frame_bytes": 2097152,
    "max_ask_text_chars": 2000,
    "soft_timeout_ms": 15000,
    "turn_timeout_ms": 300000,
    "confirm_window_ms": 10000,
}


def test_every_schema_example_is_valid(schemas: Schemas) -> None:
    for name in schemas.raw:
        if name == "common":
            continue
        for ex in schemas.examples(name):
            schemas.validate(name, ex)


@pytest.mark.parametrize("name", CLIENT)
def test_client_examples_parse(schemas: Schemas, name: str) -> None:
    for ex in schemas.examples(name):
        msg = wire.parse_client_message(json.dumps(ex))
        assert not isinstance(msg, wire.ParseError), msg
        schemas.validate("client_message", ex)


@pytest.mark.parametrize("name", SERVER)
def test_server_examples_match_union(schemas: Schemas, name: str) -> None:
    for ex in schemas.examples(name):
        schemas.validate("server_message", ex)


def _stamp(payload: dict[str, object], seq: int = 5) -> dict[str, object]:
    out = dict(payload)
    out.setdefault("seq", seq)
    return out


def test_builders_validate(schemas: Schemas) -> None:
    online = BackendInfo(BackendState.ONLINE, api="1.3")
    offline = BackendInfo(BackendState.OFFLINE, "OpenValet is not running on this Mac")
    built = {
        "welcome": [wire.welcome("01938a2e-5a10-7c22-8e3f-1b2c3d4e5f60", "none", 0, online, LIMITS)],
        "ack": [wire.ack(TID, False), wire.ack(TID, True)],
        "status": [
            wire.status(TID, "started"),
            wire.status(TID, "tool", "Read" * 30, "x" * 500),
            wire.status(TID, "slow"),
            wire.status(TID, "waiting_desktop"),
        ],
        "speak": [wire.speak(TID, 0, "Hello there.", "answer"), wire.speak(TID, 3, "y" * 900, "say")],
        "confirm": [
            wire.confirm(TID, "q_ab12", "Send it?", "Send email", "bob@example.com", 9800),
            wire.confirm(TID, "q:1.2", "", "s" * 400, "t" * 300, -5),
        ],
        "confirm_closed": [
            wire.confirm_closed(TID, "q_ab12", o)
            for o in ("approved", "denied", "changed", "answered", "expired", "skipped", "cancelled")
        ],
        "reply": [wire.reply(TID, "Done.", 1, False, 4810), wire.reply(TID, "a. " * 5000, 0, True)],
        "error": [
            wire.error("E_AGENT", "rate limited", True, TID, "rate_limit"),
            wire.error("E_UNKNOWN_TYPE", "m" * 900, False),
        ],
        "pong": [wire.pong(17)],
        "backend_state": [
            wire.backend_state(offline),
            wire.backend_state(online),
            wire.backend_state(BackendInfo(BackendState.INCOMPATIBLE, "d" * 400)),
        ],
    }
    for name, payloads in built.items():
        for p in payloads:
            stamped = p if name in ("welcome", "pong") else _stamp(p)
            schemas.validate(name, stamped)
            schemas.validate("server_message", stamped)


def test_reply_truncates_at_sentence_end() -> None:
    text = "Short sentence. " * 1000
    out = wire.reply(TID, text, 0, False)["text"]
    assert isinstance(out, str) and len(out) <= 8000 and out.endswith(".")


@pytest.mark.parametrize(
    ("raw", "code", "turn_id"),
    [
        ("not json", "E_BAD_REQUEST", None),
        ("[1,2]", "E_BAD_REQUEST", None),
        ('{"type": 5}', "E_BAD_REQUEST", None),
        ('{"type": "played", "turn_id": "' + TID + '"}', "E_UNKNOWN_TYPE", None),
        (
            json.dumps({"type": "ask", "turn_id": TID, "text": "x" * 2001, "has_frame": False}),
            "E_TOO_LARGE",
            TID,
        ),
        (json.dumps({"type": "ask", "turn_id": "bad id", "text": "x" * 2001}), "E_TOO_LARGE", None),
        (json.dumps({"type": "ask", "turn_id": TID, "text": "hi"}), "E_BAD_REQUEST", TID),
        (json.dumps({"type": "ask", "turn_id": TID, "text": "", "has_frame": False}), "E_BAD_REQUEST", TID),
        (json.dumps({"type": "ask", "turn_id": TID, "text": "hi", "has_frame": "yes"}), "E_BAD_REQUEST", TID),
        (
            json.dumps({"type": "ask", "turn_id": TID, "text": "hi", "has_frame": True, "stt_confidence": 2}),
            "E_BAD_REQUEST",
            TID,
        ),
        (json.dumps({"type": "answer", "turn_id": TID, "question_id": "q1"}), "E_BAD_REQUEST", TID),
        (json.dumps({"type": "cancel"}), "E_BAD_REQUEST", None),
        (json.dumps({"type": "ping", "nonce": -1}), "E_BAD_REQUEST", None),
        (json.dumps({"type": "hello", "protocol": 1, "device_id": "short"}), "E_BAD_REQUEST", None),
    ],
)
def test_classification_order(raw: str, code: str, turn_id: str | None) -> None:
    res = wire.parse_client_message(raw)
    assert isinstance(res, wire.ParseError)
    assert res.code == code
    assert res.turn_id == turn_id


def test_unknown_fields_ignored() -> None:
    msg = wire.parse_client_message(json.dumps({"type": "ping", "nonce": 3, "extra": {"a": 1}}))
    assert msg == wire.Ping(3)


def test_answer_parsing_prefers_fields() -> None:
    msg = wire.parse_client_message(
        json.dumps({"type": "answer", "turn_id": TID, "question_id": "q_1", "text": "yes", "approved": False})
    )
    assert msg == wire.Answer(TID, "q_1", "yes", False)


def test_parse_failures_are_rejected_by_schema_too(schemas: Schemas) -> None:
    bad = {"type": "ask", "turn_id": TID, "text": "hi"}
    assert not schemas.is_valid("ask", bad)
    assert isinstance(wire.parse_client_message(json.dumps(bad)), wire.ParseError)
