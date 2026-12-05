"""agentd API 1.3 as Glasses uses it: constants, op builders, event decoding.

Written from OpenValet's documented API (docs/plan/OPENVALET-INTEGRATION.md). Every agentd specific lives
here, so a new OpenValet API means changing this module only.
"""

from __future__ import annotations

from typing import Any

from glasses_adapter.core.ports import (
    AgentEvent,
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

API_VERSION = "1.3"
CONV = "voice:local"
MAX_LINE_BYTES = 1 << 20
CLOSING_CODES = frozenset({"bad_frame", "hello_required", "unauthorized", "version_mismatch", "slow_client"})
# ops Glasses must never send (OpenValet settings, or ones that touch other conversations)
FORBIDDEN_OPS = frozenset({"voice_settings", "set_name", "set_language", "stop_other", "sleep", "handoff"})

Op = dict[str, Any]


def op_hello(token: str, client: str, epoch: str, api: str = API_VERSION) -> Op:
    return {
        "op": "hello",
        "api": api,
        "token": token,
        "client": client,
        "client_epoch": epoch,
        "conversations": [CONV],
    }


def op_subscribe(after: tuple[str, int] | None) -> Op:
    op: Op = {"op": "subscribe", "conv": CONV}
    if after is not None:
        op["after"] = {"boot": after[0], "seq": after[1]}
    return op


def op_status() -> Op:
    return {"op": "status", "conv": CONV}


def op_ask(turn: int, text: str, attachments: list[dict[str, str]]) -> Op:
    op: Op = {"op": "ask", "conv": CONV, "turn": turn, "text": text}
    if attachments:
        op["attachments"] = [dict(a) for a in attachments]
    return op


def op_interrupt(turn: int) -> Op:
    return {"op": "interrupt", "conv": CONV, "turn": turn}


def op_confirm(question_id: str, approved: bool) -> Op:
    return {"op": "confirm", "conv": CONV, "question_id": question_id, "approved": approved}


def op_revoke_all() -> Op:
    return {"op": "revoke_all", "conv": CONV}


def op_steer(turn: int, text: str) -> Op:
    return {"op": "steer", "conv": CONV, "turn": turn, "text": text}


def op_reset(hard: bool) -> Op:
    return {"op": "reset", "conv": CONV, "hard": hard}


def op_warm() -> Op:
    return {"op": "warm", "conv": CONV}


def _int(v: object) -> int | None:
    return v if isinstance(v, int) and not isinstance(v, bool) else None


def _str(v: object, default: str | None = None) -> str | None:
    return v if isinstance(v, str) else default


def decode_event(obj: dict[str, Any]) -> AgentEvent | None:
    """Decode one agentd event line into a core event. Unknown or malformed events → None."""
    ev = obj.get("ev")
    boot = obj.get("boot")
    seq = _int(obj.get("seq"))
    if not isinstance(ev, str) or not isinstance(boot, str) or seq is None:
        return None
    turn = _int(obj.get("turn"))
    try:
        if ev == "text":
            text = _str(obj.get("text"))
            if turn is None or text is None:
                return None
            return TextEv(boot=boot, seq=seq, turn=turn, text=text, tool_follows=obj.get("tool_follows") is True)
        if ev == "say":
            text = _str(obj.get("text"))
            if turn is None or text is None:
                return None
            return SayEv(boot=boot, seq=seq, turn=turn, text=text)
        if ev == "tool_start":
            tool = _str(obj.get("tool"))
            if turn is None or tool is None:
                return None
            return ToolStartEv(boot=boot, seq=seq, turn=turn, tool=tool, narration=_str(obj.get("narration")))
        if ev == "confirm":
            qid = _str(obj.get("question_id"))
            if turn is None or not qid:
                return None
            return ConfirmEv(
                boot=boot,
                seq=seq,
                turn=turn,
                question_id=qid,
                summary=_str(obj.get("summary"), "") or "",
                target=_str(obj.get("target"), "") or "",
                question=_str(obj.get("question")),
            )
        if ev == "question_closed":
            qid = _str(obj.get("question_id"))
            outcome = _str(obj.get("outcome"))
            if not qid or not outcome:
                return None
            return QuestionClosedEv(boot=boot, seq=seq, question_id=qid, outcome=outcome)
        if ev == "status":
            sdata = obj.get("data")
            return StatusEv(boot=boot, seq=seq, turn=turn, data=dict(sdata) if isinstance(sdata, dict) else {})
        if ev == "done":
            if turn is None:
                return None
            raw_data = obj.get("data")
            data: dict[str, Any] = raw_data if isinstance(raw_data, dict) else {}
            dur = data.get("duration_s")
            duration = float(dur) if isinstance(dur, int | float) and not isinstance(dur, bool) else 0.0
            return DoneEv(
                boot=boot,
                seq=seq,
                turn=turn,
                duration_s=duration,
                interrupted=data.get("interrupted") is True,
            )
        if ev == "error":
            return ErrorEv(
                boot=boot,
                seq=seq,
                turn=turn,
                kind=_str(obj.get("kind"), "internal") or "internal",
                message=_str(obj.get("message"), "") or "",
            )
        if ev == "interrupted":
            uid = _str(obj.get("uid"))
            if not uid:
                return None
            return InterruptedEv(boot=boot, seq=seq, uid=uid)
    except (TypeError, ValueError):
        return None
    return None  # tool_end, attach, question and anything newer: ignored in v1
