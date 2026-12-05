from __future__ import annotations

from glasses_adapter.ws.replay import ReplayLog


def test_seq_and_since() -> None:
    log = ReplayLog()
    a = log.append({"type": "ack"}, 0)
    b = log.append({"type": "status"}, 0)
    assert (a["seq"], b["seq"]) == (1, 2)
    assert log.since(0, 0) == [a, b]
    assert log.since(1, 0) == [b]
    assert log.since(2, 0) == []
    assert log.since(3, 0) is None


def test_gap_by_count_and_age() -> None:
    log = ReplayLog(max_items=3, max_age_s=10)
    for _ in range(5):
        log.append({"type": "x"}, 0)
    assert log.since(1, 0) is None
    assert [m["seq"] for m in log.since(2, 0) or []] == [3, 4, 5]
    assert log.since(4, 100) is None  # everything aged out
    assert log.since(5, 100) == []


def test_append_copies() -> None:
    log = ReplayLog()
    payload: dict[str, object] = {"type": "ack"}
    log.append(payload, 0)
    assert "seq" not in payload
