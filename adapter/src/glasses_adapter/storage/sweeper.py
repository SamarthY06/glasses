"""Periodic housekeeping, never overlapping: frames, turn records, auth lockouts."""

from __future__ import annotations

import asyncio
import logging

from glasses_adapter.auth.guard import AuthGuard
from glasses_adapter.core.clock import Clock
from glasses_adapter.core.frames import FrameStore
from glasses_adapter.core.turns import TurnRegistry

_log = logging.getLogger("glasses_adapter.storage.sweeper")


async def sweep_once(*, frames: FrameStore, turns: TurnRegistry, guard: AuthGuard, clock: Clock) -> dict[str, int]:
    removed_frames = await frames.sweep()
    removed_turns = turns.sweep(clock.now_ms())
    guard.sweep()
    return {"frames": removed_frames, "turns": removed_turns}


def start_sweeper(
    *, frames: FrameStore, turns: TurnRegistry, guard: AuthGuard, clock: Clock, interval_s: float = 300
) -> asyncio.Task[None]:
    async def run() -> None:
        while True:
            try:
                result = await sweep_once(frames=frames, turns=turns, guard=guard, clock=clock)
                if any(result.values()):
                    _log.info("sweep.done", extra=result)
            except asyncio.CancelledError:
                raise
            except Exception:
                _log.exception("sweep.failed")
            await asyncio.sleep(interval_s)

    return asyncio.get_running_loop().create_task(run(), name="glasses-sweeper")
