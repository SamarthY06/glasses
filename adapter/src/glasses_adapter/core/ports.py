"""Contracts between core/ and the outside world (agentd client, WebSocket hub)."""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import StrEnum
from typing import Any, Protocol


class BackendState(StrEnum):
    CONNECTING = "connecting"
    ONLINE = "online"
    OFFLINE = "offline"
    UNAUTHORIZED = "unauthorized"
    INCOMPATIBLE = "incompatible"


@dataclass(frozen=True)
class BackendInfo:
    state: BackendState
    detail: str | None = None
    api: str | None = None


# ----------------------------------------------------------------------------- agent events


@dataclass(frozen=True, kw_only=True)
class _Ev:
    boot: str
    seq: int


@dataclass(frozen=True, kw_only=True)
class TextEv(_Ev):
    turn: int
    text: str
    tool_follows: bool = False


@dataclass(frozen=True, kw_only=True)
class SayEv(_Ev):
    turn: int
    text: str


@dataclass(frozen=True, kw_only=True)
class ToolStartEv(_Ev):
    turn: int
    tool: str
    narration: str | None = None


@dataclass(frozen=True, kw_only=True)
class ConfirmEv(_Ev):
    turn: int
    question_id: str
    summary: str
    target: str
    question: str | None = None


@dataclass(frozen=True, kw_only=True)
class QuestionClosedEv(_Ev):
    question_id: str
    outcome: str


@dataclass(frozen=True, kw_only=True)
class StatusEv(_Ev):
    turn: int | None
    data: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True, kw_only=True)
class DoneEv(_Ev):
    turn: int
    duration_s: float
    interrupted: bool = False


@dataclass(frozen=True, kw_only=True)
class ErrorEv(_Ev):
    turn: int | None
    kind: str
    message: str


@dataclass(frozen=True, kw_only=True)
class InterruptedEv(_Ev):
    uid: str


AgentEvent = TextEv | SayEv | ToolStartEv | ConfirmEv | QuestionClosedEv | StatusEv | DoneEv | ErrorEv | InterruptedEv


class AgentCallError(Exception):
    """agentd answered `ok: false`. `code` is agentd's error code (busy, paused, stale_question, ...)."""

    def __init__(self, code: str, message: str, data: dict[str, Any] | None = None) -> None:
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message
        self.data = data or {}


class AgentUnavailable(Exception):
    """The agentd link is not online (closed, connecting, or rejected)."""


# ----------------------------------------------------------------------------- ports


class AgentPort(Protocol):
    @property
    def state(self) -> BackendInfo: ...

    async def wait_online(self, timeout_s: float) -> BackendInfo: ...

    def next_turn(self) -> int: ...

    async def ask(self, turn: int, text: str, attachments: list[dict[str, str]]) -> str: ...

    async def interrupt(self, turn: int) -> bool: ...

    async def confirm(self, question_id: str, approved: bool) -> bool: ...

    async def steer(self, turn: int, text: str) -> None: ...

    async def revoke_all(self) -> None: ...

    async def reset(self, hard: bool) -> None: ...


class ClientSink(Protocol):
    def send_to(self, device_id: str, payload: dict[str, object]) -> None: ...

    def broadcast(self, payload: dict[str, object]) -> None: ...
