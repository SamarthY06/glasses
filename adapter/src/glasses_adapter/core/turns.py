"""Turn records: idempotency window (LRU 200, TTL 15 min) and checked phase transitions (PROTOCOL §8.1)."""

from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass, field
from enum import StrEnum

from glasses_adapter.core.speech import SentenceSegmenter
from glasses_adapter.core.wire import Ask


class TurnPhase(StrEnum):
    RECEIVED = "received"
    SUBMITTING = "submitting"
    STARTED = "started"
    CONFIRMING = "confirming"
    DONE = "done"
    CANCELLED = "cancelled"
    FAILED = "failed"


TERMINAL = frozenset({TurnPhase.DONE, TurnPhase.CANCELLED, TurnPhase.FAILED})

_ALLOWED: dict[TurnPhase, frozenset[TurnPhase]] = {
    TurnPhase.RECEIVED: frozenset({TurnPhase.SUBMITTING, TurnPhase.CANCELLED, TurnPhase.FAILED}),
    TurnPhase.SUBMITTING: frozenset({TurnPhase.STARTED, TurnPhase.CANCELLED, TurnPhase.FAILED}),
    TurnPhase.STARTED: frozenset({TurnPhase.CONFIRMING, TurnPhase.DONE, TurnPhase.CANCELLED, TurnPhase.FAILED}),
    TurnPhase.CONFIRMING: frozenset({TurnPhase.STARTED, TurnPhase.DONE, TurnPhase.CANCELLED, TurnPhase.FAILED}),
    TurnPhase.DONE: frozenset(),
    TurnPhase.CANCELLED: frozenset(),
    TurnPhase.FAILED: frozenset(),
}


@dataclass
class OpenQuestion:
    question_id: str
    received_mono: float
    answered: bool = False


@dataclass
class Turn:
    turn_id: str
    device_id: str
    text: str
    has_frame: bool
    phase: TurnPhase
    created_ms: int
    created_mono: float
    agent_turn: int | None = None
    chunks: int = 0
    answer: list[str] = field(default_factory=list)
    question: OpenQuestion | None = None
    terminal: dict[str, object] | None = None
    last_event_mono: float = 0.0
    last_spoken_mono: float | None = None
    last_narration_mono: float | None = None
    slow_sent: bool = False
    segmenter: SentenceSegmenter = field(default_factory=SentenceSegmenter)
    # the phone was told the turn is over, but the agentd turn may still be running (cancel, supersede)
    agent_running: bool = False

    @property
    def is_terminal(self) -> bool:
        return self.phase in TERMINAL


class TurnRegistry:
    def __init__(self, max_turns: int = 200, ttl_ms: int = 15 * 60 * 1000) -> None:
        self._turns: OrderedDict[str, Turn] = OrderedDict()
        self._by_agent: dict[int, str] = {}
        self._active: str | None = None
        self._max = max_turns
        self._ttl_ms = ttl_ms

    def __len__(self) -> int:
        return len(self._turns)

    def open(self, ask: Ask, device_id: str, now_ms: int, now_mono: float = 0.0) -> tuple[Turn, bool]:
        """Return (turn, created). An already known turn_id returns the existing record."""
        existing = self._turns.get(ask.turn_id)
        if existing is not None:
            self._turns.move_to_end(ask.turn_id)
            return existing, False
        t = Turn(
            turn_id=ask.turn_id,
            device_id=device_id,
            text=ask.text,
            has_frame=ask.has_frame,
            phase=TurnPhase.RECEIVED,
            created_ms=now_ms,
            created_mono=now_mono,
            last_event_mono=now_mono,
        )
        self._turns[ask.turn_id] = t
        self._evict()
        return t, True

    def get(self, turn_id: str) -> Turn | None:
        return self._turns.get(turn_id)

    def bind_agent_turn(self, t: Turn, n: int) -> None:
        t.agent_turn = n
        self._by_agent[n] = t.turn_id

    def by_agent_turn(self, n: int) -> Turn | None:
        tid = self._by_agent.get(n)
        return self._turns.get(tid) if tid is not None else None

    @property
    def active(self) -> Turn | None:
        if self._active is None:
            return None
        t = self._turns.get(self._active)
        if t is None or t.is_terminal:
            return None
        return t

    def set_active(self, t: Turn) -> None:
        self._active = t.turn_id

    def running_agent_turns(self) -> list[Turn]:
        """Turns whose agentd turn may still be running (started and no done/error seen)."""
        return [t for t in self._turns.values() if t.agent_running]

    def open_turns(self) -> list[Turn]:
        return [t for t in self._turns.values() if not t.is_terminal]

    def transition(self, t: Turn, to: TurnPhase) -> bool:
        if to not in _ALLOWED[t.phase]:
            return False
        t.phase = to
        return True

    def finish(self, t: Turn, terminal: dict[str, object], phase: TurnPhase) -> None:
        if phase not in TERMINAL:
            raise ValueError(f"{phase} is not terminal")
        if t.is_terminal:
            return
        t.phase = phase
        t.terminal = terminal
        t.question = None
        if self._active == t.turn_id:
            self._active = None

    def sweep(self, now_ms: int) -> int:
        """Drop terminal turns older than the TTL. Returns how many were removed."""
        old = [
            tid
            for tid, t in self._turns.items()
            if t.is_terminal and not t.agent_running and now_ms - t.created_ms > self._ttl_ms
        ]
        for tid in old:
            self._remove(tid)
        return len(old)

    def _evict(self) -> None:
        if len(self._turns) <= self._max:
            return
        for tid in list(self._turns):
            if len(self._turns) <= self._max:
                break
            t = self._turns[tid]
            if t.is_terminal and not t.agent_running:
                self._remove(tid)

    def _remove(self, tid: str) -> None:
        t = self._turns.pop(tid, None)
        if t is not None and t.agent_turn is not None and self._by_agent.get(t.agent_turn) == tid:
            del self._by_agent[t.agent_turn]
