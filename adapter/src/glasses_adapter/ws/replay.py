"""Per-device replay ring: assigns seq and keeps recent messages for resume (PROTOCOL §8)."""

from __future__ import annotations

from collections import deque


class ReplayLog:
    def __init__(self, max_items: int = 500, max_age_s: float = 600.0) -> None:
        self._items: deque[tuple[float, dict[str, object]]] = deque()
        self._max_items = max_items
        self._max_age_s = max_age_s
        self._seq = 0

    @property
    def last_seq(self) -> int:
        return self._seq

    def __len__(self) -> int:
        return len(self._items)

    def append(self, payload: dict[str, object], now: float) -> dict[str, object]:
        """Stamp the next seq on a copy of payload, store it and return it."""
        self._seq += 1
        stamped = dict(payload)
        stamped["seq"] = self._seq
        self._items.append((now, stamped))
        self._trim(now)
        return stamped

    def since(self, last_seq: int, now: float) -> list[dict[str, object]] | None:
        """Every stored message with seq > last_seq, or None if some of them are gone (a gap)."""
        self._trim(now)
        if last_seq < 0 or last_seq > self._seq:
            return None
        if last_seq == self._seq:
            return []
        oldest = int(self._items[0][1]["seq"]) if self._items else self._seq + 1  # type: ignore[call-overload]
        if last_seq + 1 < oldest:
            return None
        return [msg for _, msg in self._items if int(msg["seq"]) > last_seq]  # type: ignore[call-overload]

    def _trim(self, now: float) -> None:
        while len(self._items) > self._max_items:
            self._items.popleft()
        while self._items and now - self._items[0][0] > self._max_age_s:
            self._items.popleft()
