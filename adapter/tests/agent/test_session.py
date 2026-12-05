from __future__ import annotations

import logging
import re
from collections import deque
from pathlib import Path
from typing import Any

import pytest

from glasses_adapter.agent.session import AgentSession
from glasses_adapter.core.ports import AgentEvent, BackendInfo, BackendState, TextEv
from glasses_adapter.devtools.fake_agentd import FakeAgentd
from tests.conftest import write_voice_token
from tests.helpers import eventually


class Recorder:
    def __init__(self) -> None:
        self.events: list[AgentEvent] = []
        self.states: list[BackendInfo] = []
        self.resumed: list[tuple[bool, list[str]]] = []


def make_session(mac_home: Path, rec: Recorder, **kw: Any) -> AgentSession:
    args: dict[str, Any] = {
        "socket_path": mac_home / "run" / "agent.sock",
        "mac_home": mac_home,
        "token_file": None,
        "state_file": mac_home.parent / "glasses" / "state.json",
        "api": "1.3",
        "client_name": "glasses-adapter/test",
        "on_event": rec.events.append,
        "on_state": rec.states.append,
        "on_resumed": lambda changed, uids: rec.resumed.append((changed, uids)),
        "log": logging.getLogger("glasses_adapter.test.session"),
        "fresh_session": False,
        "backoff": (0.02, 0.05, 0.1),
        "mismatch_retry_s": 0.2,
        "drop_grace_s": 0.3,
    }
    args.update(kw)
    return AgentSession(**args)


async def online(s: AgentSession) -> None:
    await eventually(lambda: s.state.state is BackendState.ONLINE)


async def test_hello_fields_and_order(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await online(s)
        ops = [o["op"] for o in fake_agentd.received]
        assert ops == ["hello", "subscribe", "status"]
        hello = fake_agentd.received[0]
        assert hello["api"] == "1.3" and hello["conversations"] == ["voice:local"]
        assert hello["client"] == "glasses-adapter/test"
        assert re.fullmatch(r"[0-9a-f]{32}", hello["client_epoch"])
        assert "after" not in fake_agentd.received[1]
        assert s.state.api == "1.3"
        assert rec.states[-1].state is BackendState.ONLINE
    finally:
        await s.stop()


async def test_epoch_reused_and_resume_after(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await online(s)
        turn_n = s.next_turn()
        uid = await s.ask(turn_n, "hello", [])
        assert uid.endswith(f":{s.epoch}:{turn_n}")
        t = fake_agentd.current
        assert t is not None
        await fake_agentd.text(t, "one ")
        await eventually(lambda: len(rec.events) == 1)
        await fake_agentd.stop()
        await fake_agentd.text(t, "two ")  # buffered while the adapter is away
        await fake_agentd.start()
        await eventually(lambda: fake_agentd.hellos >= 2 and s.state.state is BackendState.ONLINE)
        hellos = fake_agentd.ops("hello")
        assert hellos[0]["client_epoch"] == hellos[1]["client_epoch"]
        subs = fake_agentd.ops("subscribe")
        assert subs[-1]["after"]["boot"] == fake_agentd.boot
        await eventually(lambda: len(rec.events) == 2)
        texts = [e.text for e in rec.events if isinstance(e, TextEv)]
        assert texts == ["one ", "two "]
        assert rec.resumed == [(False, [])]
    finally:
        await s.stop()


async def test_new_boot_reports_continuity_lost(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await online(s)
        await fake_agentd.restart(new_boot=True)
        await eventually(lambda: rec.resumed == [(True, [])])
        assert "after" not in fake_agentd.ops("subscribe")[-1]
    finally:
        await s.stop()


async def test_gap_resubscribes_fresh(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await online(s)
        await fake_agentd.emit({"ev": "status", "data": {"alive": True}})
        await eventually(lambda: len(rec.events) == 1)
        await fake_agentd.stop()
        fake_agentd._events = deque(maxlen=2)  # a tiny replay buffer, so the position falls out
        for _ in range(5):
            await fake_agentd.emit({"ev": "status", "data": {"alive": True}})
        await fake_agentd.start()
        await eventually(lambda: bool(rec.resumed))
        assert rec.resumed == [(True, [])]
        subs = fake_agentd.ops("subscribe")
        assert "after" in subs[-2] and "after" not in subs[-1]
        assert "status" in [o["op"] for o in fake_agentd.received[-4:]]
    finally:
        await s.stop()


async def test_token_reread_after_unauthorized(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    write_voice_token(mac_home, "f" * 64)
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await eventually(lambda: s.state.state is BackendState.UNAUTHORIZED)
        write_voice_token(mac_home, fake_agentd.token)
        await online(s)
    finally:
        await s.stop()


async def test_missing_token_is_unauthorized(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    (mac_home / "run" / "voice-token").unlink()
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await eventually(lambda: s.state.state is BackendState.UNAUTHORIZED)
        assert s.state.detail and "token" in s.state.detail
        assert fake_agentd.received == []
    finally:
        await s.stop()


async def test_version_mismatch_is_incompatible(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec, api="9.9")
    s.start()
    try:
        await eventually(lambda: s.state.state is BackendState.INCOMPATIBLE)
        assert s.state.detail and "9.9" in s.state.detail
    finally:
        await s.stop()


async def test_missing_socket_is_offline(mac_home: Path) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await eventually(lambda: s.state.state is BackendState.OFFLINE)
        r = await s.wait_online(0.05)
        assert r.state is BackendState.OFFLINE
    finally:
        await s.stop()


async def test_drop_is_connecting_then_offline(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await online(s)
        await fake_agentd.stop()
        await eventually(lambda: s.state.state is BackendState.CONNECTING)
        await eventually(lambda: s.state.state is BackendState.OFFLINE, timeout=2)
        await fake_agentd.start()
        await online(s)
    finally:
        await s.stop()


async def test_fresh_session_once_across_restarts(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    for _ in range(2):
        rec = Recorder()
        s = make_session(mac_home, rec, fresh_session=True)
        s.start()
        try:
            await online(s)
        finally:
            await s.stop()
    assert len(fake_agentd.ops("warm")) == 1
    resets = fake_agentd.ops("reset")
    assert len(resets) == 1 and resets[0]["hard"] is False
    ops = [o["op"] for o in fake_agentd.received[:5]]
    assert ops == ["hello", "warm", "reset", "subscribe", "status"]


async def test_ops_when_offline_raise(mac_home: Path) -> None:
    from glasses_adapter.core.ports import AgentUnavailable

    rec = Recorder()
    s = make_session(mac_home, rec)
    with pytest.raises(AgentUnavailable):
        await s.ask(1, "x", [])


async def test_other_epoch_interrupted_ignored(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec)
    s.start()
    try:
        await online(s)
        await fake_agentd.emit({"ev": "interrupted", "uid": "b:voice:local:other:1", "text": "x"})
        await fake_agentd.emit({"ev": "interrupted", "uid": f"b:voice:local:{s.epoch}:1", "text": "x"})
        await eventually(lambda: len(rec.events) == 1)
    finally:
        await s.stop()


async def test_orphan_turn_of_own_epoch_interrupted_on_reconnect(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    owned: set[int] = set()
    s = make_session(mac_home, rec, owns_turn=lambda n: n in owned)
    s.start()
    try:
        await online(s)
        n = s.next_turn()
        await s.ask(n, "hello", [])
        await fake_agentd.restart(new_boot=False)  # within voice grace: turn n keeps running
        await eventually(lambda: fake_agentd.hellos >= 2 and s.state.state is BackendState.ONLINE)
        interrupts = fake_agentd.ops("interrupt")
        assert [o["turn"] for o in interrupts] == [n]
        ops = [o["op"] for o in fake_agentd.received]
        assert ops[-2:] == ["status", "interrupt"]
    finally:
        await s.stop()


async def test_owned_running_turn_not_interrupted_on_reconnect(mac_home: Path, fake_agentd: FakeAgentd) -> None:
    rec = Recorder()
    s = make_session(mac_home, rec, owns_turn=lambda n: True)
    s.start()
    try:
        await online(s)
        await s.ask(s.next_turn(), "hello", [])
        await fake_agentd.restart(new_boot=False)
        await eventually(lambda: fake_agentd.hellos >= 2 and s.state.state is BackendState.ONLINE)
        assert fake_agentd.ops("interrupt") == []
    finally:
        await s.stop()


async def test_fresh_session_flag_is_keyed_by_backend(mac_home: Path, fake_agentd: FakeAgentd, tmp_path: Path) -> None:
    import json

    state_file = mac_home.parent / "glasses" / "state.json"
    state_file.parent.mkdir(parents=True, exist_ok=True)
    # set against another (dev) agentd, plus a legacy bare flag: neither applies to this socket
    state_file.write_text(json.dumps({"fresh_session_done": {str(tmp_path / "dev.sock"): True}}))
    rec = Recorder()
    s = make_session(mac_home, rec, fresh_session=True)
    s.start()
    try:
        await online(s)
    finally:
        await s.stop()
    assert len(fake_agentd.ops("warm")) == 1
    done = json.loads(state_file.read_text())["fresh_session_done"]
    assert done[str(tmp_path / "dev.sock")] is True
    assert done[str((mac_home / "run" / "agent.sock").resolve())] is True
    state_file.write_text(json.dumps({"fresh_session_done": True}))
    s = make_session(mac_home, Recorder(), fresh_session=True)
    s.start()
    try:
        await online(s)
    finally:
        await s.stop()
    assert len(fake_agentd.ops("warm")) == 2
