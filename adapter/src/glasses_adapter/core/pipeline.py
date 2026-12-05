"""The orchestrator: the only place that knows the step order of a turn.

Phone messages become agentd ops; agentd events become phone messages (PROTOCOL §3, §4, §9).
Every public handler is synchronous (never awaits), so `ack` goes out in the same step as the ask and
`speak` order equals event order. agentd ops run through one OpChain, so their issue order is fixed.
"""

from __future__ import annotations

import asyncio
import logging
from collections import deque
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from typing import Any, TypeVar

from glasses_adapter.core import wire
from glasses_adapter.core.clock import Clock
from glasses_adapter.core.confirm import classify, prompt_for
from glasses_adapter.core.frames import FrameStore
from glasses_adapter.core.opchain import OpChain
from glasses_adapter.core.ports import (
    AgentCallError,
    AgentEvent,
    AgentPort,
    AgentUnavailable,
    BackendInfo,
    BackendState,
    ClientSink,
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
from glasses_adapter.core.prompt import build_ask_text
from glasses_adapter.core.speech import to_speakable
from glasses_adapter.core.turns import OpenQuestion, Turn, TurnPhase, TurnRegistry

T = TypeVar("T")

KNOWN_AGENT_KINDS = frozenset(
    {"auth", "rate_limit", "network", "cli_missing", "timeout", "internal", "model", "paused"}
)
_NON_RETRYABLE_KINDS = frozenset({"auth", "cli_missing"})
_AGENT_KIND_MESSAGES = {
    "auth": "Claude isn't signed in on the Mac",
    "rate_limit": "Claude is rate limited right now",
    "network": "The Mac can't reach Claude",
    "cli_missing": "Claude isn't installed on the Mac",
    "timeout": "Claude took too long",
}

_BACKEND_REJECT: dict[BackendState, tuple[str, str, bool]] = {
    BackendState.OFFLINE: ("E_BACKEND_OFFLINE", "OpenValet is not running on this Mac", True),
    BackendState.CONNECTING: ("E_BACKEND_OFFLINE", "OpenValet is not reachable yet", True),
    BackendState.UNAUTHORIZED: ("E_BACKEND_AUTH", "Glasses can't sign in to OpenValet", True),
    BackendState.INCOMPATIBLE: ("E_BACKEND_INCOMPATIBLE", "OpenValet's API version is not supported", False),
}


@dataclass(frozen=True)
class PipelineConfig:
    soft_timeout_s: float = 15.0
    turn_timeout_s: float = 300.0
    backend_wait_s: float = 2.0
    frame_grace_s: float = 5.0
    confirm_window_s: float = 10.0
    asks_per_min: int = 30
    narration_quiet_s: float = 3.0
    narration_min_gap_s: float = 6.0
    backend_drop_s: float = 10.0


@dataclass
class _Timers:
    soft: asyncio.TimerHandle | None = None
    turn: asyncio.TimerHandle | None = None
    frame: asyncio.TimerHandle | None = None
    turn_deadline: float = 0.0  # loop time
    turn_remaining: float = 0.0  # while paused

    def cancel(self) -> None:
        for h in (self.soft, self.turn, self.frame):
            if h is not None:
                h.cancel()
        self.soft = self.turn = self.frame = None


def agent_turn_from_uid(uid: str) -> int | None:
    """`<boot>:<conv>:<epoch>:<turn>` → turn. The conv itself contains a colon, so take the last part."""
    tail = uid.rsplit(":", 1)[-1]
    return int(tail) if tail.isdigit() else None


class Pipeline:
    def __init__(
        self,
        *,
        turns: TurnRegistry,
        frames: FrameStore,
        agent: AgentPort,
        clients: ClientSink,
        ops: OpChain,
        clock: Clock,
        cfg: PipelineConfig,
        log: logging.Logger,
    ) -> None:
        self._turns = turns
        self._frames = frames
        self._agent = agent
        self._clients = clients
        self._ops = ops
        self._clock = clock
        self._cfg = cfg
        self._log = log
        self._timers: dict[str, _Timers] = {}
        self._rate: dict[str, deque[float]] = {}
        self._tasks: set[asyncio.Task[Any]] = set()
        self._last_backend: BackendInfo | None = None
        self._drop_timer: asyncio.TimerHandle | None = None
        self._closed = False

    # ========================================================================= phone side

    def on_ask(self, msg: wire.Ask, device_id: str) -> None:
        turn: Turn | None = None
        try:
            turn, created = self._turns.open(msg, device_id, self._clock.now_ms(), self._clock.monotonic())
            if not created:
                self._clients.send_to(device_id, wire.ack(msg.turn_id, True))
                self.resend_terminal(msg.turn_id, device_id)
                return
            self._log.info(
                "turn.ask",
                extra={"turn_id": turn.turn_id, "has_frame": msg.has_frame, "chars": len(msg.text)},
            )
            if not self._allow_rate(device_id):
                self._reject(turn, "E_RATE_LIMITED", "more than 30 questions a minute", True)
                return
            info = self._agent.state
            if info.state is BackendState.ONLINE:
                self._accept(turn)
            elif info.state is BackendState.CONNECTING:
                self._spawn(self._wait_backend_then_accept(turn), f"wait-backend-{turn.turn_id}")
            else:
                self._reject_for_backend(turn, info)
        except Exception:
            self._internal_failure(turn, "on_ask")

    def on_cancel(self, turn_id: str, device_id: str) -> None:
        t = self._turns.get(turn_id)
        try:
            if t is None or t.is_terminal or t.device_id != device_id:
                return
            self._log.info("turn.cancel", extra={"turn_id": turn_id})
            self._cancel_turn(t, "cancelled by user")
        except Exception:
            self._internal_failure(t, "on_cancel")

    def on_answer(self, msg: wire.Answer, device_id: str) -> None:
        t = self._turns.get(msg.turn_id)
        try:
            q = t.question if t is not None else None
            if t is None or t.is_terminal or t.device_id != device_id or q is None or q.question_id != msg.question_id:
                self._clients.send_to(device_id, wire.confirm_closed(msg.turn_id, msg.question_id, "expired"))
                return
            if q.answered:
                return  # one answer per question; agentd's question_closed follows the first
            if msg.approved is not None:
                decision = "yes" if msg.approved else "no"
            else:
                decision = classify(msg.text or "")
            self._log.info("turn.answer", extra={"turn_id": t.turn_id, "decision": decision})
            if decision == "stop":
                self._cancel_turn(t, "cancelled by user")
                return
            q.answered = True
            qid = q.question_id
            agent_turn = t.agent_turn
            approved = decision == "yes"
            self._chain(
                lambda: self._agent.confirm(qid, approved),
                lambda fut: self._on_confirm_result(t, qid, fut),
            )
            if decision == "change" and agent_turn is not None and msg.text:
                text = msg.text
                self._chain(lambda: self._agent.steer(agent_turn, text), self._log_failure("steer"))
        except Exception:
            self._internal_failure(t, "on_answer")

    def on_reset(self, msg: wire.Reset, device_id: str) -> None:
        try:
            info = self._agent.state
            if info.state is not BackendState.ONLINE:
                code, text, retry = _BACKEND_REJECT[info.state]
                self._clients.send_to(device_id, wire.error(code, info.detail or text, retry))
                return
            if msg.hard:
                active = self._turns.active
                if active is not None:
                    self._cancel_turn(active, "conversation reset")
            hard = msg.hard

            def done(fut: asyncio.Future[None]) -> None:
                err = _exc(fut)
                if err is not None:
                    self._log.warning("agent.reset_failed", extra={"error": type(err).__name__})
                    code, text, retry = self._code_for_failure(err)
                    self._clients.send_to(device_id, wire.error(code, text, retry))

            self._chain(lambda: self._agent.reset(hard), done)
        except Exception:
            self._internal_failure(None, "on_reset")

    def resend_terminal(self, turn_id: str, device_id: str) -> bool:
        t = self._turns.get(turn_id)
        if t is None or t.terminal is None:
            return False
        self._clients.send_to(device_id, dict(t.terminal))
        return True

    # ========================================================================= agent side

    def on_agent_event(self, ev: AgentEvent) -> None:
        t: Turn | None = None
        try:
            if isinstance(ev, QuestionClosedEv):
                self._on_question_closed(ev)
                return
            if isinstance(ev, InterruptedEv):
                n = agent_turn_from_uid(ev.uid)
                t = self._turns.by_agent_turn(n) if n is not None else None
                if t is not None:
                    t.agent_running = False
                    if not t.is_terminal:
                        self._fail(t, "E_INTERRUPTED", "OpenValet restarted. Please ask again.", True)
                return
            if isinstance(ev, StatusEv):
                t = self._turns.by_agent_turn(ev.turn) if ev.turn is not None else self._turns.active
                if t is None or t.is_terminal or t.agent_turn is None:
                    return
                self._activity(t)
                if ev.data.get("waiting_for") == "desktop":
                    self._clients.send_to(t.device_id, wire.status(t.turn_id, "waiting_desktop"))
                return
            if isinstance(ev, ErrorEv) and ev.turn is None:
                t = self._turns.active
                if t is None or t.agent_turn is None or not t.agent_running:
                    self._log.warning("agent.error_event", extra={"kind": ev.kind})
                    return
            else:
                t = self._turns.by_agent_turn(ev.turn)  # type: ignore[arg-type]
            if t is None:
                self._log.debug("agent.event_unmatched", extra={"ev": type(ev).__name__})
                return
            if isinstance(ev, DoneEv | ErrorEv):
                t.agent_running = False
            if t.is_terminal:
                return  # cancelled, superseded or timed out: the phone already has its terminal message
            self._activity(t)
            if t.phase is TurnPhase.SUBMITTING:
                self._mark_started(t)
            if isinstance(ev, TextEv):
                self._on_text(t, ev)
            elif isinstance(ev, SayEv):
                self._flush_speech(t)
                spoken = to_speakable(ev.text)
                if spoken:
                    self._speak(t, spoken, "say")
            elif isinstance(ev, ToolStartEv):
                self._on_tool_start(t, ev)
            elif isinstance(ev, ConfirmEv):
                self._on_confirm(t, ev)
            elif isinstance(ev, DoneEv):
                self._on_done(t, ev)
            elif isinstance(ev, ErrorEv):
                self._on_error(t, ev)
        except Exception:
            self._internal_failure(t, "on_agent_event")

    def on_backend(self, info: BackendInfo) -> None:
        try:
            prev = self._last_backend
            self._last_backend = info
            if prev != info:
                self._clients.broadcast(wire.backend_state(info))
            if info.state is BackendState.ONLINE:
                if self._drop_timer is not None:
                    self._drop_timer.cancel()
                    self._drop_timer = None
                return
            submitted = [t for t in self._turns.open_turns() if t.agent_turn is not None]
            if info.state is BackendState.CONNECTING:
                if submitted and self._drop_timer is None:
                    self._drop_timer = self._loop().call_later(self._cfg.backend_drop_s, self._on_drop_expired)
                return
            self._fail_submitted(info)
        except Exception:
            self._internal_failure(None, "on_backend")

    def on_agent_resumed(self, boot_changed: bool, interrupted_uids: list[str]) -> None:
        """After a reconnect. boot_changed = continuity lost (new boot or `gap`)."""
        try:
            if self._drop_timer is not None:
                self._drop_timer.cancel()
                self._drop_timer = None
            if boot_changed:
                for t in list(self._turns.running_agent_turns()) + self._turns.open_turns():
                    n = t.agent_turn
                    if n is None:
                        continue
                    was_running = t.agent_running
                    t.agent_running = False
                    if not t.is_terminal:
                        self._fail(t, "E_INTERRUPTED", "OpenValet restarted. Please ask again.", True)
                    if was_running:
                        # same boot after a gap: the turn may still run in agentd, so stop it
                        self._interrupt_agent_turn(n)
                return
            for uid in interrupted_uids:
                un = agent_turn_from_uid(uid)
                it = self._turns.by_agent_turn(un) if un is not None else None
                if it is None:
                    continue
                it.agent_running = False
                if not it.is_terminal:
                    self._fail(it, "E_INTERRUPTED", "OpenValet restarted. Please ask again.", True)
        except Exception:
            self._internal_failure(None, "on_agent_resumed")

    # ========================================================================= lifecycle

    def snapshot(self) -> dict[str, object]:
        open_turns = [
            {
                "turn_id": t.turn_id,
                "device_id": t.device_id,
                "phase": str(t.phase),
                "agent_turn": t.agent_turn,
                "chunks": t.chunks,
                "has_frame": t.has_frame,
                "confirming": t.question is not None,
            }
            for t in self._turns.open_turns()
        ]
        return {
            "turns_known": len(self._turns),
            "open_turns": open_turns,
            "agent_running": [t.agent_turn for t in self._turns.running_agent_turns()],
            "ops_pending": self._ops.pending,
        }

    async def aclose(self) -> None:
        self._closed = True
        for timers in self._timers.values():
            timers.cancel()
        self._timers.clear()
        if self._drop_timer is not None:
            self._drop_timer.cancel()
            self._drop_timer = None
        for task in list(self._tasks):
            task.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)

    # ========================================================================= internals: asks

    def _allow_rate(self, device_id: str) -> bool:
        now = self._clock.monotonic()
        q = self._rate.setdefault(device_id, deque())
        while q and now - q[0] >= 60.0:
            q.popleft()
        if len(q) >= self._cfg.asks_per_min:
            return False
        q.append(now)
        return True

    async def _wait_backend_then_accept(self, turn: Turn) -> None:
        info = await self._agent.wait_online(self._cfg.backend_wait_s)
        if turn.is_terminal or turn.phase is not TurnPhase.RECEIVED:
            return
        try:
            if info.state is BackendState.ONLINE:
                self._accept(turn)
            else:
                self._reject_for_backend(turn, info)
        except Exception:
            self._internal_failure(turn, "wait_backend")

    def _reject_for_backend(self, turn: Turn, info: BackendInfo) -> None:
        code, text, retry = _BACKEND_REJECT.get(info.state, ("E_INTERNAL", "backend state unknown", True))
        self._reject(turn, code, info.detail or text, retry)

    def _reject(self, turn: Turn, code: str, message: str, retryable: bool) -> None:
        """Rejection replaces the ack (PROTOCOL §3.2)."""
        self._log.info("turn.rejected", extra={"turn_id": turn.turn_id, "code": code})
        self._fail(turn, code, message, retryable)

    def _accept(self, turn: Turn) -> None:
        self._clients.send_to(turn.device_id, wire.ack(turn.turn_id, False))
        old = self._turns.active
        if old is not None and old is not turn:
            self._cancel_turn(old, "superseded by a newer question")
        self._turns.set_active(turn)
        self._turns.transition(turn, TurnPhase.SUBMITTING)
        self._start_timers(turn)
        self._submit_ask(turn, retried=False)

    def _submit_ask(self, turn: Turn, *, retried: bool) -> None:
        n = self._agent.next_turn()
        self._turns.bind_agent_turn(turn, n)
        turn.agent_running = True
        frame_path = self._frames.path_for(turn.turn_id) if turn.has_frame else None
        text = build_ask_text(turn.text, frame_path)
        attachments: list[dict[str, str]] = []
        if frame_path is not None and self._frames.exists(turn.turn_id):
            attachments.append({"path": str(frame_path), "kind": "image", "name": "glasses.jpg"})
        self._chain(
            lambda: self._agent.ask(n, text, attachments),
            lambda fut: self._on_ask_result(turn, n, fut, retried),
        )

    def _on_ask_result(self, turn: Turn, n: int, fut: asyncio.Future[str], retried: bool) -> None:
        try:
            err = _exc(fut)
            if err is None:
                self._log.info("turn.submitted", extra={"turn_id": turn.turn_id, "agent_turn": n})
                if not turn.is_terminal and turn.phase is TurnPhase.SUBMITTING:
                    self._mark_started(turn)
                return
            if isinstance(err, TimeoutError | AgentUnavailable):
                # the ask may have reached agentd and its reply got lost: the state is unknown, so keep
                # agent_running set and stop turn n; done/error, the interrupt result or a reconnect clears it
                self._interrupt_unknown(turn, n)
            elif turn.agent_turn == n:
                turn.agent_running = False
            if turn.is_terminal:
                return
            if isinstance(err, AgentCallError) and err.code == "busy":
                own = [t for t in self._turns.running_agent_turns() if t is not turn and t.agent_turn is not None]
                if own and not retried:
                    self._log.info("turn.busy_own", extra={"turn_id": turn.turn_id})
                    for o in own:
                        if o.agent_turn is not None:
                            self._interrupt_agent_turn(o.agent_turn)
                    self._submit_ask(turn, retried=True)
                    return
                self._fail(turn, "E_BACKEND_BUSY", "the Mac is busy with another voice request", True)
                return
            if isinstance(err, AgentCallError) and err.code == "paused":
                self._fail(turn, "E_PAUSED", "OpenValet is paused", True)
                return
            code, text, retry = self._code_for_failure(err)
            self._log.warning(
                "turn.ask_failed", extra={"turn_id": turn.turn_id, "error": type(err).__name__, "code": code}
            )
            self._fail(turn, code, text, retry)
        except Exception:
            self._internal_failure(turn, "ask_result")

    def _code_for_failure(self, err: BaseException) -> tuple[str, str, bool]:
        if isinstance(err, AgentCallError):
            if err.code == "paused":
                return "E_PAUSED", "OpenValet is paused", True
            return "E_INTERNAL", f"OpenValet refused the request ({err.code})", True
        info = self._agent.state
        if info.state is not BackendState.ONLINE:
            code, text, retry = _BACKEND_REJECT[info.state]
            return code, info.detail or text, retry
        if isinstance(err, TimeoutError):
            return "E_BACKEND_OFFLINE", "OpenValet did not answer in time", True
        return "E_BACKEND_OFFLINE", "lost the connection to OpenValet", True

    def _mark_started(self, t: Turn) -> None:
        if self._turns.transition(t, TurnPhase.STARTED):
            self._clients.send_to(t.device_id, wire.status(t.turn_id, "started"))

    # ========================================================================= internals: events

    def _on_text(self, t: Turn, ev: TextEv) -> None:
        if ev.tool_follows and not ev.text:
            # the text so far was a step line before a tool: spoken as progress, not part of the answer
            self._flush_speech(t)
            t.answer.clear()
            return
        t.answer.append(ev.text)
        for chunk in t.segmenter.feed(ev.text):
            self._speak(t, chunk, "answer")

    def _on_tool_start(self, t: Turn, ev: ToolStartEv) -> None:
        self._clients.send_to(t.device_id, wire.status(t.turn_id, "tool", ev.tool, ev.narration))
        narration = to_speakable(ev.narration or "")
        if not narration:
            return
        now = self._clock.monotonic()
        quiet = t.last_spoken_mono is None or now - t.last_spoken_mono >= self._cfg.narration_quiet_s
        spaced = t.last_narration_mono is None or now - t.last_narration_mono >= self._cfg.narration_min_gap_s
        if quiet and spaced:
            if narration[-1] not in ".!?…":
                narration += "."
            t.last_narration_mono = now
            self._speak(t, narration, "narration")

    def _on_confirm(self, t: Turn, ev: ConfirmEv) -> None:
        self._flush_speech(t)
        now = self._clock.monotonic()
        t.question = OpenQuestion(ev.question_id, now)
        self._turns.transition(t, TurnPhase.CONFIRMING)
        self._pause_timers(t)
        expires = int(self._cfg.confirm_window_s * 1000 - (self._clock.monotonic() - now) * 1000)
        self._log.info("turn.confirm", extra={"turn_id": t.turn_id, "question_id": ev.question_id})
        self._clients.send_to(
            t.device_id,
            wire.confirm(
                t.turn_id,
                ev.question_id,
                prompt_for(ev.question, ev.summary),
                ev.summary,
                ev.target,
                expires,
            ),
        )

    def _on_question_closed(self, ev: QuestionClosedEv) -> None:
        for t in self._turns.open_turns():
            if t.question is not None and t.question.question_id == ev.question_id:
                self._close_question(t, ev.outcome)
                return

    def _close_question(self, t: Turn, outcome: str) -> None:
        q = t.question
        if q is None:
            return
        t.question = None
        self._clients.send_to(t.device_id, wire.confirm_closed(t.turn_id, q.question_id, outcome))
        if t.phase is TurnPhase.CONFIRMING:
            self._turns.transition(t, TurnPhase.STARTED)
            self._resume_timers(t)

    def _on_confirm_result(self, t: Turn, qid: str, fut: asyncio.Future[bool]) -> None:
        err = _exc(fut)
        applied = fut.result() if err is None else False
        if applied:
            return  # question_closed follows from agentd
        if err is not None and not (isinstance(err, AgentCallError) and err.code == "stale_question"):
            self._log.warning("agent.confirm_failed", extra={"turn_id": t.turn_id, "error": type(err).__name__})
        if not t.is_terminal and t.question is not None and t.question.question_id == qid:
            self._close_question(t, "expired")

    def _on_done(self, t: Turn, ev: DoneEv) -> None:
        self._flush_speech(t)
        if t.question is not None:
            self._close_question(t, "cancelled" if ev.interrupted else "skipped")
        text = "".join(t.answer).strip()
        payload = wire.reply(t.turn_id, text, t.chunks, bool(ev.interrupted), int(round(ev.duration_s * 1000)))
        self._finish(t, payload, TurnPhase.DONE)
        self._log.info(
            "turn.done",
            extra={"turn_id": t.turn_id, "chunks": t.chunks, "interrupted": bool(ev.interrupted)},
        )

    def _on_error(self, t: Turn, ev: ErrorEv) -> None:
        self._flush_speech(t)
        if ev.kind == "paused":
            self._fail(t, "E_PAUSED", ev.message or "OpenValet is paused", True)
            return
        kind = ev.kind if ev.kind in KNOWN_AGENT_KINDS else "internal"
        message = ev.message or _AGENT_KIND_MESSAGES.get(kind, "Something went wrong on the Mac")
        self._fail(t, "E_AGENT", message, kind not in _NON_RETRYABLE_KINDS, agent_kind=kind)

    # ========================================================================= internals: speech

    def _speak(self, t: Turn, text: str, source: str) -> None:
        self._clients.send_to(t.device_id, wire.speak(t.turn_id, t.chunks, text, source))
        t.chunks += 1
        t.last_spoken_mono = self._clock.monotonic()

    def _flush_speech(self, t: Turn) -> None:
        for chunk in t.segmenter.flush():
            self._speak(t, chunk, "answer")

    # ========================================================================= internals: ending turns

    def _finish(self, t: Turn, payload: dict[str, object], phase: TurnPhase) -> None:
        if t.is_terminal:
            return
        self._turns.finish(t, payload, phase)
        timers = self._timers.pop(t.turn_id, None)
        if timers is not None:
            timers.cancel()
        self._clients.send_to(t.device_id, payload)

    def _fail(self, t: Turn, code: str, message: str, retryable: bool, *, agent_kind: str | None = None) -> None:
        if t.is_terminal:
            return
        if t.question is not None:
            self._close_question(t, "cancelled")
        phase = TurnPhase.CANCELLED if code == "E_CANCELLED" else TurnPhase.FAILED
        self._finish(t, wire.error(code, message, retryable, t.turn_id, agent_kind), phase)

    def _cancel_turn(self, t: Turn, message: str) -> None:
        """E_CANCELLED to the phone at once, then OpenValet's cancel sequence (PROTOCOL §9.5)."""
        q = t.question
        n = t.agent_turn
        self._fail(t, "E_CANCELLED", message, False)
        if n is None or not t.agent_running:
            return
        self._stop_agent_turn(n, q.question_id if q is not None else None)

    def _interrupt_unknown(self, turn: Turn, n: int) -> None:
        def done(fut: asyncio.Future[bool]) -> None:
            err = _exc(fut)
            if err is None and fut.result() is False and turn.agent_turn == n:
                turn.agent_running = False  # agentd says turn n is not running
            elif err is not None:
                self._log_failure("interrupt")(fut)

        self._chain(lambda: self._agent.interrupt(n), done)

    def owns_agent_turn(self, n: int) -> bool:
        """True if agentd turn n belongs to an open Glasses turn (used to find orphans after a reconnect)."""
        t = self._turns.by_agent_turn(n)
        return t is not None and not t.is_terminal

    def _interrupt_agent_turn(self, n: int) -> None:
        self._chain(lambda: self._agent.interrupt(n), self._log_failure("interrupt"))

    def _stop_agent_turn(self, n: int, question_id: str | None) -> None:
        if question_id is not None:
            self._chain(lambda: self._agent.confirm(question_id, False), self._log_failure("confirm"))
            self._chain(self._agent.revoke_all, self._log_failure("revoke_all"))
        self._interrupt_agent_turn(n)

    def _fail_submitted(self, info: BackendInfo) -> None:
        code, text, retry = _BACKEND_REJECT.get(info.state, ("E_BACKEND_OFFLINE", "OpenValet went away", True))
        for t in self._turns.open_turns():
            if t.agent_turn is not None:
                t.agent_running = False
                self._fail(t, code, info.detail or text, retry)
        for t in self._turns.running_agent_turns():
            t.agent_running = False

    def _on_drop_expired(self) -> None:
        self._drop_timer = None
        info = self._last_backend or self._agent.state
        if info.state is BackendState.ONLINE:
            return
        try:
            self._fail_submitted(
                BackendInfo(BackendState.OFFLINE, info.detail) if info.state is BackendState.CONNECTING else info
            )
        except Exception:
            self._internal_failure(None, "drop_expired")

    def _internal_failure(self, t: Turn | None, where: str) -> None:
        self._log.exception("pipeline.error", extra={"where": where, "turn_id": t.turn_id if t else None})
        if t is None:
            return
        try:
            n = t.agent_turn
            running = t.agent_running
            if not t.is_terminal:
                self._fail(t, "E_INTERNAL", "the adapter hit an internal error", True)
                if n is not None and running:
                    self._stop_agent_turn(n, None)
        except Exception:
            self._log.exception("pipeline.error_in_error", extra={"where": where})

    # ========================================================================= internals: timers

    def _loop(self) -> asyncio.AbstractEventLoop:
        return asyncio.get_running_loop()

    def _start_timers(self, t: Turn) -> None:
        loop = self._loop()
        timers = _Timers()
        self._timers[t.turn_id] = timers
        timers.turn_deadline = loop.time() + self._cfg.turn_timeout_s
        timers.turn = loop.call_later(self._cfg.turn_timeout_s, self._on_turn_timeout, t)
        timers.soft = loop.call_later(self._cfg.soft_timeout_s, self._on_soft_timeout, t)
        if t.has_frame and not self._frames.exists(t.turn_id):
            timers.frame = loop.call_later(self._cfg.frame_grace_s, self._on_frame_grace, t)

    def _activity(self, t: Turn) -> None:
        t.last_event_mono = self._clock.monotonic()
        timers = self._timers.get(t.turn_id)
        if timers is None or t.question is not None:
            return
        if timers.soft is not None:
            timers.soft.cancel()
        timers.soft = None
        if not t.slow_sent:
            timers.soft = self._loop().call_later(self._cfg.soft_timeout_s, self._on_soft_timeout, t)

    def _pause_timers(self, t: Turn) -> None:
        timers = self._timers.get(t.turn_id)
        if timers is None:
            return
        loop = self._loop()
        if timers.turn is not None:
            timers.turn_remaining = max(0.0, timers.turn_deadline - loop.time())
            timers.turn.cancel()
            timers.turn = None
        if timers.soft is not None:
            timers.soft.cancel()
            timers.soft = None

    def _resume_timers(self, t: Turn) -> None:
        timers = self._timers.get(t.turn_id)
        if timers is None or t.is_terminal:
            return
        loop = self._loop()
        if timers.turn is None:
            timers.turn_deadline = loop.time() + timers.turn_remaining
            timers.turn = loop.call_later(timers.turn_remaining, self._on_turn_timeout, t)
        if timers.soft is None and not t.slow_sent:
            timers.soft = loop.call_later(self._cfg.soft_timeout_s, self._on_soft_timeout, t)

    def _on_soft_timeout(self, t: Turn) -> None:
        timers = self._timers.get(t.turn_id)
        if timers is not None:
            timers.soft = None
        if t.is_terminal or t.question is not None or t.slow_sent:
            return
        t.slow_sent = True
        self._log.info("turn.slow", extra={"turn_id": t.turn_id})
        self._clients.send_to(t.device_id, wire.status(t.turn_id, "slow"))

    def _on_turn_timeout(self, t: Turn) -> None:
        timers = self._timers.get(t.turn_id)
        if timers is not None:
            timers.turn = None
        if t.is_terminal:
            return
        try:
            self._log.warning("turn.timeout", extra={"turn_id": t.turn_id})
            q = t.question
            n = t.agent_turn
            self._fail(t, "E_TIMEOUT", "no answer from OpenValet in time", True)
            if n is not None and t.agent_running:
                self._stop_agent_turn(n, q.question_id if q is not None else None)
        except Exception:
            self._internal_failure(t, "turn_timeout")

    def _on_frame_grace(self, t: Turn) -> None:
        timers = self._timers.get(t.turn_id)
        if timers is not None:
            timers.frame = None
        if not self._frames.exists(t.turn_id):
            self._log.warning("frame.missing", extra={"turn_id": t.turn_id})

    # ========================================================================= internals: ops

    def _chain(
        self,
        factory: Callable[[], Awaitable[T]],
        on_done: Callable[[asyncio.Future[T]], None],
    ) -> None:
        fut = self._ops.submit(factory)

        def cb(f: asyncio.Future[T]) -> None:
            if self._closed:
                _exc(f)
                return
            try:
                on_done(f)
            except Exception:
                self._log.exception("pipeline.callback_error")

        fut.add_done_callback(cb)

    def _log_failure(self, what: str) -> Callable[[asyncio.Future[Any]], None]:
        def cb(fut: asyncio.Future[Any]) -> None:
            err = _exc(fut)
            if err is not None:
                code = err.code if isinstance(err, AgentCallError) else type(err).__name__
                self._log.info("agent.op_failed", extra={"op": what, "error": code})

        return cb

    def _spawn(self, coro: Awaitable[None], name: str) -> None:
        task: asyncio.Task[None] = asyncio.ensure_future(coro)
        task.set_name(name)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)


def _exc(fut: asyncio.Future[Any]) -> BaseException | None:
    """The future's exception (marking it retrieved), or None."""
    if fut.cancelled():
        return asyncio.CancelledError()
    return fut.exception()
