from __future__ import annotations

from glasses_adapter.agent import protocol as p
from glasses_adapter.core.ports import (
    ConfirmEv,
    DoneEv,
    ErrorEv,
    InterruptedEv,
    QuestionClosedEv,
    SayEv,
    StatusEv,
    TextEv,
    ToolStartEv,
)

BASE = {"conv": "voice:local", "boot": "9f2c", "seq": 41}


def ev(**kw: object) -> dict[str, object]:
    return {**BASE, **kw}


def test_decode_every_event_type() -> None:
    uid = "9f2c:voice:local:e1:1"
    assert p.decode_event(ev(ev="text", turn=1, turn_uid=uid, text="Let me")) == TextEv(
        boot="9f2c", seq=41, turn=1, text="Let me", tool_follows=False
    )
    t = p.decode_event(ev(ev="text", turn=1, text="", tool_follows=True))
    assert isinstance(t, TextEv) and t.tool_follows
    assert p.decode_event(ev(ev="say", turn=1, text="One sec.")) == SayEv(boot="9f2c", seq=41, turn=1, text="One sec.")
    ts = p.decode_event(ev(ev="tool_start", turn=1, tool="Read", tool_use_id="t1", narration="Looking"))
    assert ts == ToolStartEv(boot="9f2c", seq=41, turn=1, tool="Read", narration="Looking")
    c = p.decode_event(ev(ev="confirm", turn=1, question_id="q_ab12", summary="Send email", target="bob"))
    assert c == ConfirmEv(boot="9f2c", seq=41, turn=1, question_id="q_ab12", summary="Send email", target="bob")
    qc = p.decode_event(ev(ev="question_closed", question_id="q_ab12", outcome="approved"))
    assert qc == QuestionClosedEv(boot="9f2c", seq=41, question_id="q_ab12", outcome="approved")
    st = p.decode_event(ev(ev="status", data={"waiting_for": "desktop"}))
    assert st == StatusEv(boot="9f2c", seq=41, turn=None, data={"waiting_for": "desktop"})
    d = p.decode_event(ev(ev="done", turn=1, data={"duration_s": 4.81, "cost": 0.01, "interrupted": True}))
    assert d == DoneEv(boot="9f2c", seq=41, turn=1, duration_s=4.81, interrupted=True)
    e = p.decode_event(ev(ev="error", turn=1, kind="rate_limit", message=""))
    assert e == ErrorEv(boot="9f2c", seq=41, turn=1, kind="rate_limit", message="")
    i = p.decode_event(ev(ev="interrupted", uid=uid, text="q"))
    assert i == InterruptedEv(boot="9f2c", seq=41, uid=uid)


def test_unknown_and_malformed_events_are_none() -> None:
    assert p.decode_event(ev(ev="tool_end", turn=1, tool="Read", tool_use_id="t")) is None
    assert p.decode_event(ev(ev="attach", turn=1, attach_id="a", path="/x")) is None
    assert p.decode_event(ev(ev="question", question_id="q", kind="route", text="t", expires_at=1.0)) is None
    assert p.decode_event(ev(ev="future_thing")) is None
    assert p.decode_event(ev(ev="text", text="no turn")) is None
    assert p.decode_event({"ev": "text", "turn": 1, "text": "no boot"}) is None
    assert p.decode_event(ev(ev="done", turn=1, data="bad")) == DoneEv(boot="9f2c", seq=41, turn=1, duration_s=0.0)


def test_op_builders() -> None:
    h = p.op_hello("tok" * 11, "glasses-adapter/0.1.0", "e" * 32)
    assert h == {
        "op": "hello",
        "api": "1.3",
        "token": "tok" * 11,
        "client": "glasses-adapter/0.1.0",
        "client_epoch": "e" * 32,
        "conversations": ["voice:local"],
    }
    assert p.op_subscribe(None) == {"op": "subscribe", "conv": "voice:local"}
    assert p.op_subscribe(("b", 4))["after"] == {"boot": "b", "seq": 4}
    assert p.op_ask(3, "hi", []) == {"op": "ask", "conv": "voice:local", "turn": 3, "text": "hi"}
    assert (
        p.op_ask(3, "hi", [{"path": "/x.jpg", "kind": "image", "name": "g.jpg"}])["attachments"][0]["kind"] == "image"
    )
    assert p.op_interrupt(2) == {"op": "interrupt", "conv": "voice:local", "turn": 2}
    assert p.op_confirm("q", False) == {
        "op": "confirm",
        "conv": "voice:local",
        "question_id": "q",
        "approved": False,
    }
    assert p.op_revoke_all() == {"op": "revoke_all", "conv": "voice:local"}
    assert p.op_steer(2, "x") == {"op": "steer", "conv": "voice:local", "turn": 2, "text": "x"}
    assert p.op_reset(True) == {"op": "reset", "conv": "voice:local", "hard": True}
    assert p.op_warm() == {"op": "warm", "conv": "voice:local"}
    assert p.op_status() == {"op": "status", "conv": "voice:local"}
