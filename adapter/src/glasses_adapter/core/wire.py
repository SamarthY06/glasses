"""Phone message parsing (PROTOCOL §2.1 classification order) and adapter payload builders.

Builders return payloads without `seq`; the WebSocket hub assigns it.
"""

from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass
from typing import Any

from glasses_adapter import PROTOCOL, __version__
from glasses_adapter.core.ids import is_id, is_question_id
from glasses_adapter.core.ports import BackendInfo

CLIENT_TYPES = frozenset({"hello", "ask", "cancel", "answer", "reset", "ping"})
_LANG_RE = re.compile(r"^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

MAX_SPEAK_CHARS = 600
MAX_REPLY_CHARS = 8000
MAX_ERROR_MESSAGE = 500
MAX_STATUS_TEXT = 200
MAX_TOOL_NAME = 64
MAX_PROMPT = 600
MAX_SUMMARY = 300
MAX_TARGET = 200
MAX_DETAIL = 200


# ----------------------------------------------------------------------------- client messages


@dataclass(frozen=True)
class Resume:
    session_id: str
    last_seq: int


@dataclass(frozen=True)
class Hello:
    protocol: int
    device_id: str
    device_name: str
    app_version: str
    resume: Resume | None = None


@dataclass(frozen=True)
class Ask:
    turn_id: str
    text: str
    has_frame: bool
    frame_captured_at: int | None = None
    lang: str | None = None
    stt_confidence: float | None = None


@dataclass(frozen=True)
class Cancel:
    turn_id: str


@dataclass(frozen=True)
class Answer:
    turn_id: str
    question_id: str
    text: str | None = None
    approved: bool | None = None


@dataclass(frozen=True)
class Reset:
    hard: bool = False


@dataclass(frozen=True)
class Ping:
    nonce: int


ClientMessage = Hello | Ask | Cancel | Answer | Reset | Ping


@dataclass(frozen=True)
class ParseError:
    code: str
    message: str
    turn_id: str | None = None
    msg_type: str | None = None


class _Invalid(Exception):
    pass


def _is_int(v: object) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _req_str(obj: dict[str, Any], key: str, lo: int, hi: int) -> str:
    v = obj.get(key)
    if not isinstance(v, str) or not lo <= len(v) <= hi:
        raise _Invalid(f"{key}: expected a string of {lo} to {hi} characters")
    return v


def _req_id(obj: dict[str, Any], key: str) -> str:
    v = obj.get(key)
    if not is_id(v):
        raise _Invalid(f"{key}: not a valid id")
    assert isinstance(v, str)
    return v


def _req_bool(obj: dict[str, Any], key: str) -> bool:
    v = obj.get(key)
    if not isinstance(v, bool):
        raise _Invalid(f"{key}: expected a boolean")
    return v


def _opt_bool(obj: dict[str, Any], key: str) -> bool | None:
    if key not in obj:
        return None
    return _req_bool(obj, key)


def _req_nonneg_int(obj: dict[str, Any], key: str) -> int:
    v = obj.get(key)
    if not _is_int(v) or v < 0:  # type: ignore[operator]
        raise _Invalid(f"{key}: expected a non-negative integer")
    assert isinstance(v, int)
    return v


def _parse_hello(o: dict[str, Any]) -> Hello:
    proto = o.get("protocol")
    if not _is_int(proto):
        raise _Invalid("protocol: expected an integer")
    assert isinstance(proto, int)
    resume: Resume | None = None
    if "resume" in o:
        r = o["resume"]
        if not isinstance(r, dict):
            raise _Invalid("resume: expected an object")
        resume = Resume(session_id=_req_id(r, "session_id"), last_seq=_req_nonneg_int(r, "last_seq"))
    return Hello(
        protocol=proto,
        device_id=_req_id(o, "device_id"),
        device_name=_req_str(o, "device_name", 1, 64),
        app_version=_req_str(o, "app_version", 1, 32),
        resume=resume,
    )


def _parse_ask(o: dict[str, Any]) -> Ask:
    turn_id = _req_id(o, "turn_id")
    text = _req_str(o, "text", 1, 2000)
    has_frame = _req_bool(o, "has_frame")
    captured = _req_nonneg_int(o, "frame_captured_at") if "frame_captured_at" in o else None
    lang: str | None = None
    if "lang" in o:
        lv = o["lang"]
        if not isinstance(lv, str) or not _LANG_RE.fullmatch(lv):
            raise _Invalid("lang: not a BCP-47 tag")
        lang = lv
    conf: float | None = None
    if "stt_confidence" in o:
        cv = o["stt_confidence"]
        if isinstance(cv, bool) or not isinstance(cv, int | float) or not math.isfinite(cv) or not 0 <= cv <= 1:
            raise _Invalid("stt_confidence: expected a number from 0 to 1")
        conf = float(cv)
    return Ask(turn_id, text, has_frame, captured, lang, conf)


def _parse_answer(o: dict[str, Any]) -> Answer:
    turn_id = _req_id(o, "turn_id")
    qid = o.get("question_id")
    if not is_question_id(qid):
        raise _Invalid("question_id: not valid")
    assert isinstance(qid, str)
    text = _req_str(o, "text", 1, 500) if "text" in o else None
    approved = _opt_bool(o, "approved")
    if text is None and approved is None:
        raise _Invalid("answer needs text or approved")
    return Answer(turn_id, qid, text, approved)


def parse_client_message(text: str, max_ask_chars: int = 2000) -> ClientMessage | ParseError:
    try:
        obj = json.loads(text)
    except (ValueError, RecursionError):
        return ParseError("E_BAD_REQUEST", "not valid JSON")
    if not isinstance(obj, dict) or not isinstance(obj.get("type"), str):
        return ParseError("E_BAD_REQUEST", "expected a JSON object with a string type")
    mtype: str = obj["type"]
    if mtype not in CLIENT_TYPES:
        return ParseError("E_UNKNOWN_TYPE", f"unknown type {json.dumps(mtype[:40])}", msg_type=mtype)
    raw_tid = obj.get("turn_id")
    turn_id = raw_tid if is_id(raw_tid) else None
    if mtype == "ask":
        t = obj.get("text")
        if isinstance(t, str) and len(t) > max_ask_chars:
            return ParseError("E_TOO_LARGE", f"text is longer than {max_ask_chars} characters", turn_id, mtype)
    try:
        if mtype == "hello":
            return _parse_hello(obj)
        if mtype == "ask":
            return _parse_ask(obj)
        if mtype == "cancel":
            return Cancel(_req_id(obj, "turn_id"))
        if mtype == "answer":
            return _parse_answer(obj)
        if mtype == "reset":
            return Reset(hard=bool(_opt_bool(obj, "hard")))
        return Ping(_req_nonneg_int(obj, "nonce"))
    except _Invalid as e:
        return ParseError("E_BAD_REQUEST", f"{mtype}: {e}", turn_id, mtype)


# ----------------------------------------------------------------------------- builders


def _clip(s: str, n: int) -> str:
    return s if len(s) <= n else s[: max(0, n - 1)].rstrip() + "…"


def backend_dict(b: BackendInfo) -> dict[str, object]:
    out: dict[str, object] = {"state": str(b.state)}
    if b.detail:
        out["detail"] = _clip(b.detail, MAX_DETAIL)
    if b.api:
        out["api"] = b.api[:16]
    return out


def welcome(
    session_id: str, resume: str, replayed: int, backend: BackendInfo, limits: dict[str, int]
) -> dict[str, object]:
    return {
        "type": "welcome",
        "seq": 0,
        "protocol": PROTOCOL,
        "session_id": session_id,
        "adapter_version": __version__,
        "resume": resume,
        "replayed": replayed,
        "backend": backend_dict(backend),
        "limits": dict(limits),
    }


def ack(turn_id: str, duplicate: bool) -> dict[str, object]:
    return {"type": "ack", "turn_id": turn_id, "duplicate": duplicate}


def status(turn_id: str, state: str, tool: str | None = None, text: str | None = None) -> dict[str, object]:
    out: dict[str, object] = {"type": "status", "turn_id": turn_id, "state": state}
    if tool:
        out["tool"] = tool[:MAX_TOOL_NAME]
    if text:
        out["text"] = _clip(text, MAX_STATUS_TEXT)
    return out


def speak(turn_id: str, index: int, text: str, source: str) -> dict[str, object]:
    return {
        "type": "speak",
        "turn_id": turn_id,
        "index": index,
        "text": _clip(text, MAX_SPEAK_CHARS),
        "source": source,
    }


def confirm(
    turn_id: str, question_id: str, prompt: str, summary: str, target: str, expires_in_ms: int
) -> dict[str, object]:
    return {
        "type": "confirm",
        "turn_id": turn_id,
        "question_id": question_id,
        "prompt": _clip(prompt, MAX_PROMPT) or "Shall I go ahead?",
        "summary": _clip(summary, MAX_SUMMARY),
        "target": _clip(target, MAX_TARGET),
        "expires_in_ms": max(0, int(expires_in_ms)),
    }


def confirm_closed(turn_id: str, question_id: str, outcome: str) -> dict[str, object]:
    return {"type": "confirm_closed", "turn_id": turn_id, "question_id": question_id, "outcome": outcome}


def truncate_reply(text: str, limit: int = MAX_REPLY_CHARS) -> str:
    """Cut at the last sentence end that fits, else at a word boundary."""
    if len(text) <= limit:
        return text
    head = text[:limit]
    cut = max(head.rfind(". "), head.rfind("! "), head.rfind("? "), head.rfind("\n"))
    if cut >= limit // 2:
        return head[: cut + 1].rstrip()
    sp = head.rfind(" ")
    return (head[:sp] if sp > 0 else head).rstrip()


def reply(turn_id: str, text: str, chunks: int, interrupted: bool, duration_ms: int | None = None) -> dict[str, object]:
    out: dict[str, object] = {
        "type": "reply",
        "turn_id": turn_id,
        "text": truncate_reply(text),
        "chunks": chunks,
        "interrupted": interrupted,
    }
    if duration_ms is not None:
        out["duration_ms"] = max(0, int(duration_ms))
    return out


def error(
    code: str, message: str, retryable: bool, turn_id: str | None = None, agent_kind: str | None = None
) -> dict[str, object]:
    out: dict[str, object] = {
        "type": "error",
        "code": code,
        "message": _clip(message, MAX_ERROR_MESSAGE),
        "retryable": retryable,
    }
    if turn_id is not None:
        out["turn_id"] = turn_id
    if agent_kind is not None:
        out["agent_kind"] = agent_kind
    return out


def pong(nonce: int) -> dict[str, object]:
    return {"type": "pong", "seq": 0, "nonce": nonce}


def backend_state(backend: BackendInfo) -> dict[str, object]:
    return {"type": "backend_state", "backend": backend_dict(backend)}
