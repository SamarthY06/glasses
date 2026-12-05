from __future__ import annotations

import asyncio
import logging
from collections import deque
from pathlib import Path
from typing import Any

import pytest

from glasses_adapter.core.frames import FrameStore
from glasses_adapter.core.opchain import OpChain
from glasses_adapter.core.pipeline import Pipeline, PipelineConfig, agent_turn_from_uid
from glasses_adapter.core.ports import (
    AgentCallError,
    AgentUnavailable,
    BackendInfo,
    BackendState,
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
from glasses_adapter.core.prompt import NO_FRAME_NOTE
from glasses_adapter.core.turns import TurnRegistry
from glasses_adapter.core.wire import Answer, Ask, Reset
from tests.helpers import JPEG, Schemas, eventually

DEV = "device-00000001"
DEV2 = "device-00000002"
T1 = "turn-0000000001"
T2 = "turn-0000000002"


class FakeClock:
    def __init__(self) -> None:
        self.mono = 1000.0

    def now_ms(self) -> int:
        return int(self.mono * 1000)

    def monotonic(self) -> float:
        return self.mono


class FakeAgent:
    def __init__(self) -> None:
        self.state = BackendInfo(BackendState.ONLINE, api="1.3")
        self.calls: list[tuple[Any, ...]] = []
        self.ask_results: deque[Any] = deque()
        self.confirm_results: deque[Any] = deque()
        self.interrupt_results: deque[Any] = deque()
        self._n = 0
        self._changed = asyncio.Event()

    def set_state(self, info: BackendInfo) -> None:
        self.state = info
        self._changed.set()

    async def wait_online(self, timeout_s: float) -> BackendInfo:
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_s
        while self.state.state is BackendState.CONNECTING and loop.time() < deadline:
            self._changed.clear()
            try:
                await asyncio.wait_for(self._changed.wait(), deadline - loop.time())
            except TimeoutError:
                break
        return self.state

    def next_turn(self) -> int:
        self._n += 1
        return self._n

    async def ask(self, turn: int, text: str, attachments: list[dict[str, str]]) -> str:
        self.calls.append(("ask", turn, text, attachments))
        r = self.ask_results.popleft() if self.ask_results else f"boot:voice:local:e:{turn}"
        if isinstance(r, BaseException):
            raise r
        return str(r)

    async def interrupt(self, turn: int) -> bool:
        self.calls.append(("interrupt", turn))
        r = self.interrupt_results.popleft() if self.interrupt_results else True
        if isinstance(r, BaseException):
            raise r
        return bool(r)

    async def confirm(self, question_id: str, approved: bool) -> bool:
        self.calls.append(("confirm", question_id, approved))
        r = self.confirm_results.popleft() if self.confirm_results else True
        if isinstance(r, BaseException):
            raise r
        return bool(r)

    async def steer(self, turn: int, text: str) -> None:
        self.calls.append(("steer", turn, text))

    async def revoke_all(self) -> None:
        self.calls.append(("revoke_all",))

    async def reset(self, hard: bool) -> None:
        self.calls.append(("reset", hard))

    def names(self) -> list[str]:
        return [c[0] for c in self.calls]


class FakeSink:
    def __init__(self) -> None:
        self.sent: list[tuple[str, dict[str, object]]] = []
        self.seq = 0

    def send_to(self, device_id: str, payload: dict[str, object]) -> None:
        self.sent.append((device_id, payload))

    def broadcast(self, payload: dict[str, object]) -> None:
        self.sent.append(("*", payload))

    def types(self, device: str = DEV) -> list[str]:
        return [str(p["type"]) for d, p in self.sent if d == device]

    def of(self, mtype: str, device: str = DEV) -> list[dict[str, object]]:
        return [p for d, p in self.sent if d == device and p["type"] == mtype]


class Rig:
    def __init__(self, tmp: Path, **cfg: Any) -> None:
        self.agent = FakeAgent()
        self.sink = FakeSink()
        self.clock = FakeClock()
        self.frames = FrameStore(tmp / "frames")
        self.turns = TurnRegistry()
        self.ops = OpChain()
        self.ops.start()
        defaults: dict[str, Any] = {
            "soft_timeout_s": 5.0,
            "turn_timeout_s": 10.0,
            "backend_wait_s": 0.2,
            "frame_grace_s": 0.05,
            "backend_drop_s": 0.1,
        }
        defaults.update(cfg)
        self.p = Pipeline(
            turns=self.turns,
            frames=self.frames,
            agent=self.agent,
            clients=self.sink,
            ops=self.ops,
            clock=self.clock,
            cfg=PipelineConfig(**defaults),
            log=logging.getLogger("glasses_adapter.test"),
        )

    def ask(self, turn_id: str = T1, text: str = "What is this?", has_frame: bool = False, dev: str = DEV) -> None:
        self.p.on_ask(Ask(turn_id, text, has_frame), dev)

    def ev(self, cls: Any, **kw: Any) -> None:
        kw.setdefault("boot", "b1")
        kw.setdefault("seq", 0)
        self.p.on_agent_event(cls(**kw))

    async def settle(self) -> None:
        for _ in range(10):
            await asyncio.sleep(0)
        await asyncio.sleep(0.005)

    async def close(self) -> None:
        await self.p.aclose()
        await self.ops.aclose()


@pytest.fixture
async def rig(tmp_path: Path):  # type: ignore[no-untyped-def]
    r = Rig(tmp_path)
    yield r
    await r.close()


async def started(rig: Rig, turn_id: str = T1, **kw: Any) -> None:
    rig.ask(turn_id, **kw)
    await rig.settle()


def validate_all(schemas: Schemas, sink: FakeSink) -> None:
    for i, (_, p) in enumerate(sink.sent):
        stamped = dict(p)
        stamped.setdefault("seq", i + 1)
        schemas.validate("server_message", stamped)


async def test_ack_in_same_call_and_ask_text(rig: Rig, schemas: Schemas) -> None:
    rig.ask(text="What time is it?")
    assert rig.sink.types() == ["ack"]  # before any await
    await rig.settle()
    assert rig.agent.calls[0] == ("ask", 1, "What time is it?" + NO_FRAME_NOTE, [])
    assert rig.sink.types() == ["ack", "status"]
    assert rig.sink.of("status")[0]["state"] == "started"
    validate_all(schemas, rig.sink)


async def test_frame_path_in_text_and_attachment_only_when_file_exists(rig: Rig) -> None:
    rig.ask(T1, has_frame=True)
    await rig.settle()
    path = rig.frames.path_for(T1)
    _, _, text, atts = rig.agent.calls[0]
    assert str(path) in text and atts == []
    await rig.frames.put(T2, JPEG)
    rig.ask(T2, has_frame=True)
    await rig.settle()
    ask2 = [c for c in rig.agent.calls if c[0] == "ask"][1]
    assert ask2[3] == [{"path": str(rig.frames.path_for(T2)), "kind": "image", "name": "glasses.jpg"}]


async def test_streaming_speak_order_and_reply(rig: Rig, schemas: Schemas) -> None:
    await started(rig)
    for part in ["That's a bottle ", "of olive oil. ", "The label says ", "extra virgin, from Crete."]:
        rig.ev(TextEv, turn=1, text=part)
    speaks = rig.sink.of("speak")
    assert [s["text"] for s in speaks] == ["That's a bottle of olive oil."]
    rig.ev(DoneEv, turn=1, duration_s=4.81)
    speaks = rig.sink.of("speak")
    assert [s["index"] for s in speaks] == [0, 1]
    assert speaks[1]["text"] == "The label says extra virgin, from Crete."
    reply = rig.sink.of("reply")[0]
    assert reply["text"] == "That's a bottle of olive oil. The label says extra virgin, from Crete."
    assert reply["chunks"] == 2 and reply["interrupted"] is False and reply["duration_ms"] == 4810
    assert rig.sink.types()[-1] == "reply"
    validate_all(schemas, rig.sink)


async def test_tool_follows_clears_answer_buffer(rig: Rig) -> None:
    await started(rig)
    rig.ev(TextEv, turn=1, text="Let me look")
    rig.ev(TextEv, turn=1, text="", tool_follows=True)
    rig.ev(TextEv, turn=1, text="It is a cup.")
    rig.ev(DoneEv, turn=1, duration_s=1)
    assert [s["text"] for s in rig.sink.of("speak")] == ["Let me look", "It is a cup."]
    assert rig.sink.of("reply")[0]["text"] == "It is a cup."
    assert rig.sink.of("reply")[0]["chunks"] == 2


async def test_say_flushes_segmenter_first(rig: Rig) -> None:
    await started(rig)
    rig.ev(TextEv, turn=1, text="Checking the")
    rig.ev(SayEv, turn=1, text="One sec, checking the label.")
    speaks = rig.sink.of("speak")
    assert [(s["source"], s["text"]) for s in speaks] == [
        ("answer", "Checking the"),
        ("say", "One sec, checking the label."),
    ]


async def test_narration_rate_rule(rig: Rig) -> None:
    await started(rig)
    rig.ev(ToolStartEv, turn=1, tool="Read", narration="Looking at the photo")
    assert rig.sink.of("speak")[0] == {
        "type": "speak",
        "turn_id": T1,
        "index": 0,
        "text": "Looking at the photo.",
        "source": "narration",
    }
    statuses = rig.sink.of("status")
    assert statuses[-1]["state"] == "tool" and statuses[-1]["tool"] == "Read"
    rig.clock.mono += 4  # quiet for 3 s, but only 4 s since the last narration
    rig.ev(ToolStartEv, turn=1, tool="Grep", narration="Searching")
    assert len(rig.sink.of("speak")) == 1
    rig.clock.mono += 3
    rig.ev(ToolStartEv, turn=1, tool="Grep", narration="Searching again")
    assert len(rig.sink.of("speak")) == 2
    rig.ev(TextEv, turn=1, text="Answer. ")
    rig.ev(TextEv, turn=1, text="More")
    rig.clock.mono += 7
    rig.clock.mono -= 0  # spoken just now via answer: not quiet
    rig.ev(TextEv, turn=1, text=". Next")
    rig.ev(ToolStartEv, turn=1, tool="Read", narration="Reading")
    assert all(s["text"] != "Reading." for s in rig.sink.of("speak"))


async def test_confirm_round_trip_yes(tmp_path: Path, schemas: Schemas) -> None:
    rig = Rig(tmp_path, soft_timeout_s=0.05)
    try:
        await started(rig)
        rig.ev(TextEv, turn=1, text="I'll send it")
        rig.ev(
            ConfirmEv,
            turn=1,
            question_id="q_1",
            summary="Send email",
            target="bob@example.com",
            question="Send the email to Bob?",
        )
        confirm = rig.sink.of("confirm")[0]
        assert confirm["prompt"] == "Send the email to Bob?"
        assert 9000 < int(confirm["expires_in_ms"]) <= 10000  # type: ignore[call-overload]
        assert rig.sink.types()[-2:] == ["speak", "confirm"]  # flushed before the confirm
        await asyncio.sleep(0.12)
        assert not [s for s in rig.sink.of("status") if s["state"] == "slow"]  # paused while confirming
        rig.p.on_answer(Answer(T1, "q_1", "yes go ahead"), DEV)
        await rig.settle()
        assert rig.agent.calls[-1] == ("confirm", "q_1", True)
        rig.ev(QuestionClosedEv, question_id="q_1", outcome="approved")
        assert rig.sink.of("confirm_closed")[0]["outcome"] == "approved"
        await asyncio.sleep(0.12)
        assert len([s for s in rig.sink.of("status") if s["state"] == "slow"]) == 1
        validate_all(schemas, rig.sink)
    finally:
        await rig.close()


@pytest.mark.parametrize(
    ("answer", "expected"),
    [
        (Answer(T1, "q_1", approved=True), [("confirm", "q_1", True)]),
        (Answer(T1, "q_1", approved=False), [("confirm", "q_1", False)]),
        (Answer(T1, "q_1", "no"), [("confirm", "q_1", False)]),
        (
            Answer(T1, "q_1", "no, send it to Priya instead"),
            [("confirm", "q_1", False), ("steer", 1, "no, send it to Priya instead")],
        ),
        (Answer(T1, "q_1", "stop"), [("confirm", "q_1", False), ("revoke_all",), ("interrupt", 1)]),
    ],
)
async def test_answer_mapping(rig: Rig, answer: Answer, expected: list[tuple[Any, ...]]) -> None:
    await started(rig)
    rig.ev(ConfirmEv, turn=1, question_id="q_1", summary="Send", target="x")
    before = len(rig.agent.calls)
    rig.p.on_answer(answer, DEV)
    await rig.settle()
    assert rig.agent.calls[before:] == expected
    if answer.text == "stop":
        err = rig.sink.of("error")[0]
        assert err["code"] == "E_CANCELLED"
        assert rig.sink.of("confirm_closed")[0]["outcome"] == "cancelled"


async def test_stale_question_becomes_expired(rig: Rig) -> None:
    await started(rig)
    rig.ev(ConfirmEv, turn=1, question_id="q_1", summary="Send", target="x")
    rig.agent.confirm_results.append(AgentCallError("stale_question", "gone"))
    rig.p.on_answer(Answer(T1, "q_1", "yes"), DEV)
    await rig.settle()
    assert rig.sink.of("confirm_closed")[0]["outcome"] == "expired"
    rig.ev(TextEv, turn=1, text="Okay. ")  # the turn continues
    assert rig.sink.of("speak")


async def test_answer_for_closed_question_is_expired(rig: Rig) -> None:
    await started(rig)
    rig.p.on_answer(Answer(T1, "q_zz", "yes"), DEV)
    rig.p.on_answer(Answer("unknown-turn-1", "q_zz", "yes"), DEV)
    assert [c["outcome"] for c in rig.sink.of("confirm_closed")] == ["expired", "expired"]
    await rig.settle()
    assert "confirm" not in rig.agent.names()


async def test_cancel_without_confirm_drops_later_events(rig: Rig) -> None:
    await started(rig)
    rig.p.on_cancel(T1, DEV)
    assert rig.sink.types()[-1] == "error" and rig.sink.of("error")[0]["code"] == "E_CANCELLED"
    await rig.settle()
    assert rig.agent.calls[-1] == ("interrupt", 1)
    rig.ev(TextEv, turn=1, text="late words. more")
    rig.ev(DoneEv, turn=1, duration_s=1, interrupted=True)
    assert not rig.sink.of("speak") and not rig.sink.of("reply")
    assert rig.turns.running_agent_turns() == []
    rig.p.on_cancel(T1, DEV)  # cancelling a finished turn does nothing
    assert len(rig.sink.of("error")) == 1


async def test_cancel_from_other_device_ignored(rig: Rig) -> None:
    await started(rig)
    rig.p.on_cancel(T1, DEV2)
    assert not rig.sink.of("error")


async def test_supersede_order(rig: Rig) -> None:
    await started(rig, T1)
    rig.ask(T2, "second")
    err = rig.sink.of("error")[0]
    assert err["turn_id"] == T1 and err["code"] == "E_CANCELLED" and "superseded" in str(err["message"])
    await rig.settle()
    assert rig.agent.names() == ["ask", "interrupt", "ask"]
    assert rig.agent.calls[1] == ("interrupt", 1) and rig.agent.calls[2][1] == 2


async def test_busy_with_own_turn_interrupts_and_retries(rig: Rig) -> None:
    await started(rig, T1)
    rig.p.on_cancel(T1, DEV)  # agent turn 1 still running (no done yet)
    rig.agent.ask_results.append(AgentCallError("busy", "running"))
    rig.ask(T2, "next")
    await rig.settle()
    await rig.settle()
    assert rig.agent.names() == ["ask", "interrupt", "ask", "interrupt", "ask"]
    assert rig.agent.calls[-1][1] == 3
    assert rig.sink.of("status")[-1] == {"type": "status", "turn_id": T2, "state": "started"}


async def test_busy_foreign(rig: Rig) -> None:
    rig.agent.ask_results.append(AgentCallError("busy", "running"))
    await started(rig)
    assert rig.sink.of("error")[0]["code"] == "E_BACKEND_BUSY"


async def test_ask_timeout_keeps_turn_running_and_interrupts_it(rig: Rig) -> None:
    rig.agent.ask_results.append(TimeoutError())
    await started(rig, T1)
    await rig.settle()
    assert rig.sink.of("error")[0]["code"] == "E_BACKEND_OFFLINE"
    assert rig.agent.names() == ["ask", "interrupt"] and rig.agent.calls[1] == ("interrupt", 1)
    t1 = rig.turns.by_agent_turn(1)
    assert t1 is not None and t1.agent_running  # stopped=True: done(interrupted) will clear it
    assert not rig.p.owns_agent_turn(1)
    # agentd still says busy (done not seen yet): the busy-own path finds turn 1 and retries
    rig.agent.ask_results.append(AgentCallError("busy", "running"))
    rig.ask(T2, "next")
    await rig.settle()
    await rig.settle()
    assert rig.agent.names()[-3:] == ["ask", "interrupt", "ask"]
    assert rig.sink.of("status", DEV)[-1] == {"type": "status", "turn_id": T2, "state": "started"}
    assert rig.p.owns_agent_turn(3)


async def test_ask_unavailable_cleared_when_interrupt_says_not_running(rig: Rig) -> None:
    rig.agent.ask_results.append(AgentUnavailable("lost"))
    rig.agent.interrupt_results.append(False)
    await started(rig, T1)
    await rig.settle()
    t1 = rig.turns.by_agent_turn(1)
    assert t1 is not None and not t1.agent_running
    assert rig.sink.of("error")[0]["code"] == "E_BACKEND_OFFLINE"


@pytest.mark.parametrize(
    ("exc", "code"),
    [(AgentCallError("paused", "p"), "E_PAUSED"), (AgentCallError("bad_args", "b"), "E_INTERNAL")],
)
async def test_ask_failures(rig: Rig, exc: Exception, code: str) -> None:
    rig.agent.ask_results.append(exc)
    await started(rig)
    assert rig.sink.of("error")[0]["code"] == code


@pytest.mark.parametrize(
    ("kind", "code", "agent_kind", "retryable"),
    [
        ("rate_limit", "E_AGENT", "rate_limit", True),
        ("auth", "E_AGENT", "auth", False),
        ("cli_missing", "E_AGENT", "cli_missing", False),
        ("paused", "E_PAUSED", None, True),
        ("brand_new_kind", "E_AGENT", "internal", True),
    ],
)
async def test_error_event_kinds(
    rig: Rig, schemas: Schemas, kind: str, code: str, agent_kind: str | None, retryable: bool
) -> None:
    await started(rig)
    rig.ev(ErrorEv, turn=1, kind=kind, message="")
    err = rig.sink.of("error")[0]
    assert err["code"] == code and err.get("agent_kind") == agent_kind and err["retryable"] is retryable
    assert err["message"]
    validate_all(schemas, rig.sink)


async def test_soft_timeout_once(tmp_path: Path) -> None:
    rig = Rig(tmp_path, soft_timeout_s=0.03)
    try:
        await started(rig)
        await asyncio.sleep(0.15)
        rig.ev(TextEv, turn=1, text="x")
        await asyncio.sleep(0.15)
        assert len([s for s in rig.sink.of("status") if s["state"] == "slow"]) == 1
    finally:
        await rig.close()


async def test_turn_timeout_interrupts(tmp_path: Path) -> None:
    rig = Rig(tmp_path, turn_timeout_s=0.05)
    try:
        await started(rig)
        await asyncio.sleep(0.12)
        await rig.settle()
        assert rig.sink.of("error")[0]["code"] == "E_TIMEOUT"
        assert rig.agent.calls[-1] == ("interrupt", 1)
    finally:
        await rig.close()


async def test_turn_timeout_paused_while_confirming(tmp_path: Path) -> None:
    rig = Rig(tmp_path, turn_timeout_s=0.08)
    try:
        await started(rig)
        rig.ev(ConfirmEv, turn=1, question_id="q_1", summary="s", target="t")
        await asyncio.sleep(0.15)
        assert not rig.sink.of("error")
        rig.ev(QuestionClosedEv, question_id="q_1", outcome="denied")
        await asyncio.sleep(0.15)
        assert rig.sink.of("error")[0]["code"] == "E_TIMEOUT"
    finally:
        await rig.close()


@pytest.mark.parametrize(
    ("state", "code"),
    [
        (BackendState.OFFLINE, "E_BACKEND_OFFLINE"),
        (BackendState.UNAUTHORIZED, "E_BACKEND_AUTH"),
        (BackendState.INCOMPATIBLE, "E_BACKEND_INCOMPATIBLE"),
    ],
)
async def test_backend_rejections_replace_ack(rig: Rig, state: BackendState, code: str) -> None:
    rig.agent.state = BackendInfo(state, "detail here")
    rig.ask()
    assert rig.sink.types() == ["error"]
    err = rig.sink.of("error")[0]
    assert err["code"] == code and err["turn_id"] == T1 and err["message"] == "detail here"
    await rig.settle()
    assert rig.agent.calls == []


async def test_connecting_waits_then_accepts(rig: Rig) -> None:
    rig.agent.state = BackendInfo(BackendState.CONNECTING)
    rig.ask()
    assert rig.sink.sent == []
    await asyncio.sleep(0.05)
    rig.agent.set_state(BackendInfo(BackendState.ONLINE, api="1.3"))
    await eventually(lambda: "ack" in rig.sink.types())
    await rig.settle()
    assert rig.agent.names() == ["ask"]


async def test_connecting_times_out(rig: Rig) -> None:
    rig.agent.state = BackendInfo(BackendState.CONNECTING)
    rig.ask()
    await asyncio.sleep(0.3)
    assert rig.sink.types() == ["error"] and rig.sink.of("error")[0]["code"] == "E_BACKEND_OFFLINE"


async def test_boot_change_interrupts_open_turn(rig: Rig) -> None:
    await started(rig)
    rig.p.on_agent_resumed(True, [])
    assert rig.sink.of("error")[0]["code"] == "E_INTERRUPTED"


async def test_hello_interrupted_uid(rig: Rig) -> None:
    await started(rig)
    rig.p.on_agent_resumed(False, ["b0:voice:local:epoch:1"])
    assert rig.sink.of("error")[0]["code"] == "E_INTERRUPTED"


async def test_interrupted_event(rig: Rig) -> None:
    await started(rig)
    rig.ev(InterruptedEv, uid="b1:voice:local:e:1")
    assert rig.sink.of("error")[0]["code"] == "E_INTERRUPTED"


def test_uid_parsing() -> None:
    assert agent_turn_from_uid("9f2c:voice:local:e1:12") == 12
    assert agent_turn_from_uid("garbage") is None


async def test_status_waiting_desktop(rig: Rig) -> None:
    await started(rig)
    rig.ev(StatusEv, turn=1, data={"waiting_for": "desktop"})
    assert rig.sink.of("status")[-1]["state"] == "waiting_desktop"


async def test_throwing_handler_fails_only_its_turn(rig: Rig) -> None:
    await started(rig, T1)
    t1 = rig.turns.get(T1)
    assert t1 is not None

    def boom(_: str) -> list[str]:
        raise RuntimeError("bug")

    t1.segmenter.feed = boom  # type: ignore[method-assign]
    rig.ev(TextEv, turn=1, text="hello")
    assert rig.sink.of("error")[0]["code"] == "E_INTERNAL"
    await rig.settle()
    rig.ask(T2, "next one")
    await rig.settle()
    rig.ev(TextEv, turn=2, text="Works fine. ")
    rig.ev(DoneEv, turn=2, duration_s=1)
    assert rig.sink.of("reply")[0]["turn_id"] == T2


async def test_duplicate_ask_resends_terminal(rig: Rig) -> None:
    await started(rig)
    rig.ev(TextEv, turn=1, text="Done.")
    rig.ev(DoneEv, turn=1, duration_s=1)
    n_asks = rig.agent.names().count("ask")
    rig.ask()
    assert rig.sink.types()[-2:] == ["ack", "reply"]
    assert rig.sink.of("ack")[-1]["duplicate"] is True
    await rig.settle()
    assert rig.agent.names().count("ask") == n_asks


async def test_duplicate_of_running_turn_only_acks(rig: Rig) -> None:
    await started(rig)
    rig.ask()
    assert rig.sink.types()[-1] == "ack" and rig.sink.of("ack")[-1]["duplicate"] is True


async def test_rate_limit(tmp_path: Path) -> None:
    rig = Rig(tmp_path, asks_per_min=2)
    try:
        rig.ask("turn-a0000001")
        rig.ask("turn-a0000002")
        rig.ask("turn-a0000003")
        assert rig.sink.of("error")[-1]["code"] == "E_RATE_LIMITED"
        rig.clock.mono += 61
        rig.ask("turn-a0000004")
        assert rig.sink.of("ack")[-1]["turn_id"] == "turn-a0000004"
    finally:
        await rig.close()


async def test_backend_broadcast_and_drop(rig: Rig) -> None:
    await started(rig)
    rig.p.on_backend(BackendInfo(BackendState.CONNECTING, "Connecting"))
    rig.p.on_backend(BackendInfo(BackendState.CONNECTING, "Connecting"))
    assert [p["type"] for d, p in rig.sink.sent if d == "*"] == ["backend_state"]
    await asyncio.sleep(0.2)
    assert rig.sink.of("error")[0]["code"] == "E_BACKEND_OFFLINE"


async def test_backend_offline_fails_submitted_turns(rig: Rig) -> None:
    await started(rig)
    rig.p.on_backend(BackendInfo(BackendState.UNAUTHORIZED, "token"))
    assert rig.sink.of("error")[0]["code"] == "E_BACKEND_AUTH"


async def test_reset(rig: Rig) -> None:
    rig.p.on_reset(Reset(), DEV)
    await rig.settle()
    assert rig.agent.calls == [("reset", False)]
    await started(rig)
    rig.p.on_reset(Reset(hard=True), DEV)
    await rig.settle()
    assert rig.sink.of("error")[0]["code"] == "E_CANCELLED"
    assert rig.agent.calls[-2:] == [("interrupt", 1), ("reset", True)]
    rig.agent.state = BackendInfo(BackendState.OFFLINE)
    rig.p.on_reset(Reset(), DEV)
    err = rig.sink.of("error")[-1]
    assert err["code"] == "E_BACKEND_OFFLINE" and "turn_id" not in err


async def test_frame_missing_logged(rig: Rig, caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.WARNING, logger="glasses_adapter")
    logging.getLogger("glasses_adapter").propagate = True
    await started(rig, has_frame=True)
    await asyncio.sleep(0.1)
    assert any(r.getMessage() == "frame.missing" for r in caplog.records)


async def test_snapshot(rig: Rig) -> None:
    await started(rig)
    snap = rig.p.snapshot()
    assert snap["open_turns"][0]["turn_id"] == T1  # type: ignore[index]
