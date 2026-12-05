from __future__ import annotations

from glasses_adapter.core.turns import TurnPhase, TurnRegistry
from glasses_adapter.core.wire import Ask


def ask(i: int) -> Ask:
    return Ask(turn_id=f"turn-{i:08d}", text=f"q{i}", has_frame=False)


def test_open_is_idempotent() -> None:
    reg = TurnRegistry()
    t, created = reg.open(ask(1), "dev-00000001", 0)
    t2, created2 = reg.open(ask(1), "dev-00000001", 5)
    assert created and not created2 and t is t2


def test_transitions_are_checked() -> None:
    reg = TurnRegistry()
    t, _ = reg.open(ask(1), "dev-00000001", 0)
    assert not reg.transition(t, TurnPhase.CONFIRMING)
    assert reg.transition(t, TurnPhase.SUBMITTING)
    assert reg.transition(t, TurnPhase.STARTED)
    assert reg.transition(t, TurnPhase.CONFIRMING)
    assert reg.transition(t, TurnPhase.STARTED)
    reg.finish(t, {"type": "reply"}, TurnPhase.DONE)
    assert t.is_terminal and t.terminal == {"type": "reply"}
    assert not reg.transition(t, TurnPhase.STARTED)


def test_active_and_agent_binding() -> None:
    reg = TurnRegistry()
    t, _ = reg.open(ask(1), "dev-00000001", 0)
    reg.set_active(t)
    reg.bind_agent_turn(t, 7)
    assert reg.active is t and reg.by_agent_turn(7) is t
    reg.finish(t, {"type": "error"}, TurnPhase.FAILED)
    assert reg.active is None


def test_lru_and_ttl() -> None:
    reg = TurnRegistry(max_turns=3, ttl_ms=1000)
    turns = []
    for i in range(3):
        t, _ = reg.open(ask(i), "d-000000001", i)
        reg.finish(t, {"type": "reply"}, TurnPhase.DONE)
        turns.append(t)
    reg.open(ask(10), "d-000000001", 10)
    assert reg.get(turns[0].turn_id) is None and len(reg) == 3
    assert reg.sweep(5000) == 2
    assert len(reg) == 1  # the open turn is kept


def test_running_agent_turn_not_evicted() -> None:
    reg = TurnRegistry(max_turns=1, ttl_ms=1)
    t, _ = reg.open(ask(1), "d-000000001", 0)
    t.agent_running = True
    reg.finish(t, {"type": "error"}, TurnPhase.CANCELLED)
    assert reg.sweep(10_000) == 0
    assert reg.running_agent_turns() == [t]
