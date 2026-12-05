from __future__ import annotations

from pathlib import Path

import pytest

from glasses_adapter.agent.link import AgentClosed, AgentLink
from glasses_adapter.core.ports import AgentCallError
from glasses_adapter.devtools.fake_agentd import FakeAgentd

HELLO = {
    "op": "hello",
    "api": "1.3",
    "token": "t" * 64,
    "client": "c",
    "client_epoch": "e",
    "conversations": ["voice:local"],
}


async def test_fake_enforces_the_api_subset(short_dir: Path) -> None:
    fake = FakeAgentd(short_dir / "x.sock", "t" * 64)
    await fake.start()
    try:
        link = await AgentLink.open(fake.socket_path, lambda _: None)
        with pytest.raises(AgentCallError) as e:
            await link.call({"op": "status", "conv": "voice:local"})
        assert e.value.code == "hello_required"
        with pytest.raises(AgentClosed):
            await link.call({"op": "status", "conv": "voice:local"})

        link2 = await AgentLink.open(fake.socket_path, lambda _: None)
        data = await link2.call(HELLO)
        assert data["kind"] == "voice" and data["boot"] == fake.boot
        assert (await link2.call({"op": "ask", "conv": "voice:local", "turn": 1, "text": "hi"}))["turn_uid"]
        with pytest.raises(AgentCallError) as e:
            await link2.call({"op": "ask", "conv": "voice:local", "turn": 2, "text": "again"})
        assert e.value.code == "busy"
        assert (await link2.call({"op": "interrupt", "conv": "voice:local", "turn": 1}))["stopped"] is True
        with pytest.raises(AgentCallError) as e:
            await link2.call({"op": "ask", "conv": "voice:local", "turn": 1, "text": "reuse"})
        assert e.value.code == "bad_args"
        with pytest.raises(AgentCallError) as e:
            await link2.call({"op": "confirm", "conv": "voice:local", "question_id": "q_x", "approved": True})
        assert e.value.code == "stale_question"
        with pytest.raises(AgentCallError) as e:
            await link2.call({"op": "ask", "conv": "chat:1", "turn": 5, "text": "x"})
        assert e.value.code == "forbidden_conversation"
        await link2.close()

        fake.set_close_mode("unauthorized")
        link3 = await AgentLink.open(fake.socket_path, lambda _: None)
        with pytest.raises(AgentCallError) as e:
            await link3.call(HELLO)
        assert e.value.code == "unauthorized"
        await link.close()
        await link3.close()
    finally:
        await fake.stop()
