"""Wiring only: builds every component, connects them, and runs until a signal. No logic lives here."""

from __future__ import annotations

import asyncio
import contextlib
import os
import signal
from dataclasses import dataclass, field

from aiohttp import web

from glasses_adapter import __version__
from glasses_adapter.agent.session import AgentSession
from glasses_adapter.auth.guard import AuthGuard
from glasses_adapter.auth.pairing import lan_addresses
from glasses_adapter.auth.token import load_or_create_token, watch_token
from glasses_adapter.config import Config, redacted
from glasses_adapter.core.clock import Clock, SystemClock
from glasses_adapter.core.frames import FrameStore
from glasses_adapter.core.ids import new_id
from glasses_adapter.core.opchain import OpChain
from glasses_adapter.core.pipeline import Pipeline, PipelineConfig
from glasses_adapter.core.turns import TurnRegistry
from glasses_adapter.http.server import PortInUseError, build_app, start_http
from glasses_adapter.log import get_logger, recent, setup_logging
from glasses_adapter.storage.sweeper import start_sweeper
from glasses_adapter.ws.hub import CLOSE_TOKEN_ROTATED, Hub, HubConfig

_log = get_logger("app")


@dataclass
class AdapterHandle:
    port: int
    hub: Hub
    agent: AgentSession
    pipeline: Pipeline
    guard: AuthGuard
    frames: FrameStore
    turns: TurnRegistry
    _runner: web.AppRunner
    _ops: OpChain
    _tasks: list[asyncio.Task[None]] = field(default_factory=list)
    _stopped: bool = False

    async def stop(self, reason: str) -> None:
        if self._stopped:
            return
        self._stopped = True
        _log.info("adapter.stopping", extra={"reason": reason})
        await self.hub.shutdown()
        for t in self._tasks:
            t.cancel()
        await asyncio.gather(*self._tasks, return_exceptions=True)
        await self.pipeline.aclose()
        await self._ops.aclose()
        await self.agent.stop()
        await self._runner.cleanup()
        _log.info("adapter.stopped")


async def start_adapter(cfg: Config, *, clock: Clock | None = None) -> AdapterHandle:
    clk = clock or SystemClock()
    token = await asyncio.to_thread(load_or_create_token, cfg.token_path, cfg.token_override)
    frames = FrameStore(cfg.frames_dir)
    turns = TurnRegistry()
    ops = OpChain()
    ops.start()
    holder: dict[str, Pipeline] = {}

    def pipeline() -> Pipeline:
        return holder["p"]

    agent = AgentSession(
        socket_path=cfg.agent_socket,
        mac_home=cfg.mac_home,
        token_file=cfg.agent_token_file,
        state_file=cfg.state_file,
        api=cfg.agent_api,
        client_name=f"glasses-adapter/{__version__}",
        on_event=lambda ev: pipeline().on_agent_event(ev),
        on_state=lambda info: pipeline().on_backend(info),
        on_resumed=lambda changed, uids: pipeline().on_agent_resumed(changed, uids),
        owns_turn=lambda n: pipeline().owns_agent_turn(n),
        log=get_logger("agent"),
        fresh_session=cfg.fresh_session,
        backoff=cfg.agent_backoff,
        mismatch_retry_s=cfg.agent_mismatch_retry_s,
        drop_grace_s=cfg.backend_drop_s,
    )
    hub = Hub(
        session_id=new_id(),
        pipeline_ref=pipeline,
        backend=lambda: agent.state,
        limits=cfg.limits(),
        log=get_logger("ws"),
        cfg=HubConfig(
            max_devices=cfg.max_devices,
            hello_timeout_s=cfg.hello_timeout_s,
            idle_timeout_s=cfg.idle_timeout_s,
            heartbeat_s=cfg.heartbeat_s,
            max_message_bytes=cfg.max_ws_message_bytes,
            max_ask_text_chars=cfg.max_ask_text_chars,
            send_queue_size=cfg.send_queue_size,
            replay_max_items=cfg.replay_max_items,
            replay_max_age_s=cfg.replay_max_age_s,
        ),
    )
    holder["p"] = Pipeline(
        turns=turns,
        frames=frames,
        agent=agent,
        clients=hub,
        ops=ops,
        clock=clk,
        cfg=PipelineConfig(
            soft_timeout_s=cfg.soft_timeout_ms / 1000,
            turn_timeout_s=cfg.turn_timeout_ms / 1000,
            backend_wait_s=cfg.backend_wait_s,
            frame_grace_s=cfg.frame_grace_s,
            confirm_window_s=cfg.confirm_window_ms / 1000,
            backend_drop_s=cfg.backend_drop_s,
        ),
        log=get_logger("pipeline"),
    )
    guard = AuthGuard(token, clk)

    async def status() -> dict[str, object]:
        usage = await asyncio.to_thread(frames.usage)
        return {
            "adapter_version": __version__,
            "hub": hub.snapshot(),
            "backend": agent.snapshot(),
            "pipeline": pipeline().snapshot(),
            "frames": {"dir": str(cfg.frames_dir), **usage},
            "recent_logs": recent()[-50:],
        }

    app = build_app(guard=guard, hub=hub, frames=frames, status=status, clock=clk, max_frame_bytes=cfg.max_frame_bytes)
    try:
        runner, port = await start_http(app, cfg.host, cfg.port)
    except BaseException:
        await ops.aclose()
        raise
    agent.start()
    tasks = [start_sweeper(frames=frames, turns=turns, guard=guard, clock=clk, interval_s=cfg.sweep_interval_s)]
    if cfg.token_override is None:

        def on_token_change(new_token: str) -> None:
            guard.set_token(new_token)
            _log.warning("auth.token_changed")
            task = asyncio.get_running_loop().create_task(hub.close_all(CLOSE_TOKEN_ROTATED, "token rotated"))
            tasks.append(task)

        tasks.append(watch_token(cfg.token_path, on_token_change, cfg.token_watch_interval_s))
    handle = AdapterHandle(
        port=port,
        hub=hub,
        agent=agent,
        pipeline=pipeline(),
        guard=guard,
        frames=frames,
        turns=turns,
        _runner=runner,
        _ops=ops,
        _tasks=tasks,
    )
    return handle


async def _serve_async(cfg: Config) -> int:
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    reason: list[str] = []

    def on_signal(name: str) -> None:
        reason.append(name)
        stop.set()

    for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        with contextlib.suppress(NotImplementedError, RuntimeError):
            loop.add_signal_handler(sig, on_signal, sig.name)
    _log.info("adapter.starting", extra={"version": __version__, "config": redacted(cfg)})
    try:
        handle = await start_adapter(cfg)
    except PortInUseError:
        return 2
    hosts = await asyncio.to_thread(lan_addresses)
    _log.info("adapter.ready", extra={"port": handle.port, "hosts": hosts})
    await stop.wait()
    hard = loop.call_later(3.0, lambda: os._exit(0))
    try:
        await asyncio.wait_for(handle.stop(reason[0] if reason else "signal"), cfg.shutdown_grace_s)
    except TimeoutError:
        _log.warning("adapter.stop_timeout")
    finally:
        hard.cancel()
    return 0


def serve(cfg: Config) -> int:
    setup_logging(cfg.log_level)
    try:
        return asyncio.run(_serve_async(cfg))
    except KeyboardInterrupt:
        return 0
