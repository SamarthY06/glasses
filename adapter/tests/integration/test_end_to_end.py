from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from typing import Any

import aiohttp

from glasses_adapter.app import AdapterHandle, start_adapter
from glasses_adapter.auth.token import rotate_token
from glasses_adapter.config import Config
from glasses_adapter.core.ports import BackendState
from glasses_adapter.devtools.fake_agentd import FakeAgentd, FakeTurn, demo_script
from tests.helpers import JPEG, Phone, Schemas, auth_headers, eventually

Connect = Callable[..., Awaitable[Phone]]
T1 = "f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
T2 = "a1b2c3d4-0000-4000-8000-000000000002"


def ask(turn_id: str = T1, text: str = "What am I looking at?", has_frame: bool = False) -> dict[str, Any]:
    return {"type": "ask", "turn_id": turn_id, "text": text, "has_frame": has_frame, "lang": "en-US"}


def validate(schemas: Schemas, msgs: list[dict[str, Any]]) -> None:
    for m in msgs:
        schemas.validate("server_message", m)


async def test_full_turn_with_frame(
    adapter: AdapterHandle,
    fake_agentd: FakeAgentd,
    connect: Connect,
    http: aiohttp.ClientSession,
    schemas: Schemas,
) -> None:
    async def script(info: dict[str, Any]) -> None:
        t: FakeTurn = info["fake_turn"]
        await fake_agentd.tool(t, "Read", "Looking at the photo")
        await fake_agentd.stream(t, "That's a bottle of olive oil. The label says extra virgin, from Crete.")
        await fake_agentd.done(t, 4.81)

    fake_agentd.on_ask = script
    phone = await connect(adapter)
    welcome = await phone.hello()
    assert welcome["backend"] == {"state": "online", "api": "1.3"}
    r = await http.put(
        f"http://127.0.0.1:{adapter.port}/v1/frames/{T1}",
        data=JPEG,
        headers={**auth_headers(), "Content-Type": "image/jpeg"},
    )
    assert r.status == 201
    await phone.send(ask(has_frame=True))
    msgs = await phone.collect_turn(T1)
    validate(schemas, msgs)
    types = [m["type"] for m in msgs]
    assert types[0] == "ack" and types[1] == "status" and types[-1] == "reply"
    speaks = [m for m in msgs if m["type"] == "speak"]
    assert speaks[0] == {**speaks[0], "source": "narration", "text": "Looking at the photo.", "index": 0}
    assert [s["text"] for s in speaks[1:]] == [
        "That's a bottle of olive oil.",
        "The label says extra virgin, from Crete.",
    ]
    reply = msgs[-1]
    assert reply["chunks"] == 3 and reply["duration_ms"] == 4810
    assert reply["text"] == "That's a bottle of olive oil. The label says extra virgin, from Crete."
    seqs = [m["seq"] for m in msgs]
    assert seqs == sorted(seqs) and len(set(seqs)) == len(seqs)
    agent_ask = fake_agentd.ops("ask")[0]
    frame_path = str(adapter.frames.path_for(T1))
    assert frame_path in agent_ask["text"]
    assert agent_ask["attachments"] == [{"path": frame_path, "kind": "image", "name": "glasses.jpg"}]
    # a retried ask is idempotent: duplicate ack + the same reply, nothing new sent to OpenValet
    await phone.send(ask(has_frame=True))
    dup = await phone.expect("ack")
    assert dup["duplicate"] is True
    again = await phone.expect("reply")
    assert again["text"] == reply["text"] and again["seq"] > reply["seq"]
    assert len(fake_agentd.ops("ask")) == 1
    await phone.close()


async def test_resume_replays_after_phone_drop(
    adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect
) -> None:
    go = asyncio.Event()

    async def script(info: dict[str, Any]) -> None:
        t: FakeTurn = info["fake_turn"]
        await go.wait()
        await fake_agentd.stream(t, "First sentence here. Second sentence here.")
        await fake_agentd.done(t, 1.0)

    fake_agentd.on_ask = script
    phone = await connect(adapter)
    welcome = await phone.hello()
    await phone.send(ask(text="Tell me two things"))
    await phone.expect("ack")
    started = await phone.expect("status", state="started")
    last_seq = started["seq"]
    await phone.close()
    go.set()
    await eventually(lambda: bool(adapter.turns.get(T1) and adapter.turns.get(T1).is_terminal))  # type: ignore[union-attr]
    phone2 = await connect(adapter)
    w2 = await phone2.hello(resume={"session_id": welcome["session_id"], "last_seq": last_seq})
    assert w2["resume"] == "replayed" and w2["replayed"] == 3
    replayed = [await phone2.recv() for _ in range(3)]
    assert [m["type"] for m in replayed] == ["speak", "speak", "reply"]
    assert replayed[0]["seq"] == last_seq + 1
    await phone2.close()
    # an unknown session resets the seq counter
    phone3 = await connect(adapter)
    w3 = await phone3.hello(resume={"session_id": "00000000-0000-7000-8000-000000000000", "last_seq": 3})
    assert w3["resume"] == "reset" and w3["replayed"] == 0
    await phone3.send({"type": "ask", "turn_id": T1, "text": "Tell me two things", "has_frame": False})
    ack = await phone3.expect("ack")
    assert ack["seq"] == 1 and ack["duplicate"] is True
    await phone3.close()


async def test_confirm_yes_round_trip(
    adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect, schemas: Schemas
) -> None:
    fake_agentd.on_ask = demo_script(fake_agentd, word_delay_s=0)
    phone = await connect(adapter)
    await phone.hello()
    await phone.send(ask(text="Send a message to Bob"))
    confirm = await phone.expect("confirm")
    assert confirm["prompt"] == "Send the demo message to your demo contact?"
    assert 0 < confirm["expires_in_ms"] <= 10000
    await phone.send({"type": "answer", "turn_id": T1, "question_id": confirm["question_id"], "text": "yes please"})
    closed = await phone.expect("confirm_closed")
    assert closed["outcome"] == "approved"
    reply = await phone.expect("reply")
    assert "sent" in reply["text"]
    assert fake_agentd.ops("confirm")[0]["approved"] is True
    validate(schemas, phone.seen)
    await phone.close()


async def test_cancel_during_confirm_op_order(
    adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect
) -> None:
    fake_agentd.on_ask = demo_script(fake_agentd, word_delay_s=0)
    phone = await connect(adapter)
    await phone.hello()
    await phone.send(ask(text="Send a message to Bob"))
    confirm = await phone.expect("confirm")
    await phone.send({"type": "cancel", "turn_id": T1})
    closed = await phone.expect("confirm_closed")
    assert closed["outcome"] == "cancelled"
    err = await phone.expect("error")
    assert err["code"] == "E_CANCELLED" and err["turn_id"] == T1
    await eventually(lambda: bool(fake_agentd.ops("interrupt")))
    tail = [o["op"] for o in fake_agentd.received if o["op"] in ("confirm", "revoke_all", "interrupt")]
    assert tail == ["confirm", "revoke_all", "interrupt"]
    assert fake_agentd.ops("confirm")[0] == {
        **fake_agentd.ops("confirm")[0],
        "approved": False,
        "question_id": confirm["question_id"],
    }
    await asyncio.sleep(0.1)
    assert not [m for m in phone.seen if m["type"] == "reply"]
    await phone.close()


async def test_backend_offline_then_back(adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect) -> None:
    phone = await connect(adapter)
    await phone.hello()
    await fake_agentd.stop()
    first = await phone.expect("backend_state")
    assert first["backend"]["state"] == "connecting"
    offline = await phone.expect("backend_state", timeout=3)
    assert offline["backend"]["state"] == "offline"
    await phone.send(ask())
    err = await phone.expect("error")
    assert err["code"] == "E_BACKEND_OFFLINE" and err["turn_id"] == T1 and err["retryable"] is True
    assert not [m for m in phone.seen if m["type"] == "ack"]
    await fake_agentd.start()
    back = await phone.expect("backend_state", timeout=3)
    assert back["backend"]["state"] == "online"
    await phone.close()


async def test_new_boot_mid_turn_is_interrupted(
    adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect
) -> None:
    async def script(info: dict[str, Any]) -> None:
        await fake_agentd.text(info["fake_turn"], "Working on it")

    fake_agentd.on_ask = script
    phone = await connect(adapter)
    await phone.hello()
    await phone.send(ask())
    await phone.expect("status", state="started")
    await fake_agentd.restart(new_boot=True)
    err = await phone.expect("error", timeout=3)
    assert err["code"] == "E_INTERRUPTED" and err["turn_id"] == T1
    await eventually(lambda: adapter.agent.state.state is BackendState.ONLINE)
    # the next question works on the new boot
    fake_agentd.on_ask = demo_script(fake_agentd, word_delay_s=0)
    await phone.send(ask(T2, "Hello there"))
    reply = await phone.expect("reply", turn_id=T2)
    assert "I heard: Hello there" in reply["text"]
    await phone.close()


async def test_supersede_with_new_ask(adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect) -> None:
    async def slow(info: dict[str, Any]) -> None:
        t: FakeTurn = info["fake_turn"]
        if t.text.startswith("first"):
            await fake_agentd.text(t, "Thinking")
            return
        await fake_agentd.stream(t, "Second answer.")
        await fake_agentd.done(t)

    fake_agentd.on_ask = slow
    phone = await connect(adapter)
    await phone.hello()
    await phone.send(ask(T1, "first question"))
    await phone.expect("status", state="started")
    await phone.send(ask(T2, "second question"))
    err = await phone.expect("error", turn_id=T1)
    assert err["code"] == "E_CANCELLED"
    reply = await phone.expect("reply", turn_id=T2)
    assert reply["text"] == "Second answer."
    ops = [o["op"] for o in fake_agentd.received if o["op"] in ("ask", "interrupt")]
    assert ops == ["ask", "interrupt", "ask"]
    await phone.close()


async def test_reset_sends_agentd_reset(adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect) -> None:
    phone = await connect(adapter)
    await phone.hello()
    await phone.send({"type": "reset"})
    await eventually(lambda: bool(fake_agentd.ops("reset")))
    assert fake_agentd.ops("reset")[0]["hard"] is False
    await phone.close()


async def test_token_rotation_closes_4401(
    make_cfg: Callable[..., Config], fake_agentd: FakeAgentd, connect: Connect, http: aiohttp.ClientSession
) -> None:
    cfg = make_cfg(token_override=None)
    handle = await start_adapter(cfg)
    try:
        token = cfg.token_path.read_text().strip()
        phone = await connect(handle, token=token)
        await phone.hello()
        await asyncio.sleep(0.1)
        new = rotate_token(cfg.token_path)
        assert await phone.wait_closed() == 4401
        r = await http.get(f"http://127.0.0.1:{handle.port}/v1/status", headers=auth_headers(token))
        assert r.status == 401
        r = await http.get(f"http://127.0.0.1:{handle.port}/v1/status", headers=auth_headers(new))
        assert r.status == 200
    finally:
        await handle.stop("test")


async def test_adapter_never_sends_settings_ops(
    adapter: AdapterHandle, fake_agentd: FakeAgentd, connect: Connect
) -> None:
    fake_agentd.on_ask = demo_script(fake_agentd, word_delay_s=0)
    phone = await connect(adapter)
    await phone.hello()
    await phone.send(ask(text="hello"))
    await phone.expect("reply")
    await phone.send({"type": "reset", "hard": True})
    await eventually(lambda: bool(fake_agentd.ops("reset")))
    forbidden = {"voice_settings", "set_name", "set_language", "stop_other", "sleep", "handoff"}
    assert not [o for o in fake_agentd.received if o.get("op") in forbidden]
    await phone.close()
