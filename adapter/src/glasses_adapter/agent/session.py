"""The persistent agentd session: implements core.ports.AgentPort (PROTOCOL §9.1, §9.7).

Supervisor loop: token → connect → hello → (first run: warm + reset) → subscribe → status → online.
On a drop it reconnects with backoff and resumes the event stream with `subscribe.after`.
"""

from __future__ import annotations

import asyncio
import contextlib
import errno
import json
import logging
import os
import time
from collections.abc import Callable, Sequence
from pathlib import Path
from typing import Any

from glasses_adapter.agent import protocol as p
from glasses_adapter.agent.link import AgentClosed, AgentLink
from glasses_adapter.agent.token import read_voice_token
from glasses_adapter.core.ids import new_epoch
from glasses_adapter.core.ports import (
    AgentCallError,
    AgentEvent,
    AgentUnavailable,
    BackendInfo,
    BackendState,
    InterruptedEv,
)

DEFAULT_BACKOFF: tuple[float, ...] = (0.2, 0.5, 1.0, 2.0, 4.0, 8.0, 10.0)

_OFFLINE_DETAIL = "OpenValet is not running on this Mac"
_NO_TOKEN_DETAIL = "OpenValet's voice token was not found"
_UNAUTHORIZED_DETAIL = "OpenValet rejected the voice token"
_CONNECTING_DETAIL = "Connecting to OpenValet"


class _Failure(Exception):
    def __init__(self, info: BackendInfo, retry_s: float | None = None) -> None:
        super().__init__(info.detail or str(info.state))
        self.info = info
        self.retry_s = retry_s


class AgentSession:
    def __init__(
        self,
        *,
        socket_path: Path,
        mac_home: Path,
        token_file: Path | None,
        state_file: Path,
        api: str,
        client_name: str,
        on_event: Callable[[AgentEvent], None],
        on_state: Callable[[BackendInfo], None],
        on_resumed: Callable[[bool, list[str]], None],
        log: logging.Logger,
        owns_turn: Callable[[int], bool] | None = None,
        fresh_session: bool = True,
        backoff: Sequence[float] = DEFAULT_BACKOFF,
        mismatch_retry_s: float = 60.0,
        drop_grace_s: float = 10.0,
        op_timeout_s: float = 10.0,
    ) -> None:
        self._socket_path = socket_path
        self._mac_home = mac_home
        self._token_file = token_file
        self._state_file = state_file
        self._api = api
        self._client = client_name
        self._on_event = on_event
        self._on_state = on_state
        self._on_resumed = on_resumed
        self._owns_turn = owns_turn
        self._log = log
        self._fresh = fresh_session
        self._backoff = tuple(backoff) or DEFAULT_BACKOFF
        self._mismatch_retry_s = mismatch_retry_s
        self._drop_grace_s = drop_grace_s
        self._op_timeout_s = op_timeout_s

        self.epoch = new_epoch()
        self._turn_counter = 0
        self._state = BackendInfo(BackendState.CONNECTING, _CONNECTING_DETAIL)
        self._state_changed = asyncio.Event()
        self._link: AgentLink | None = None
        self._task: asyncio.Task[None] | None = None
        self._stopping = False
        self._boot: str | None = None
        self._last_seq: int | None = None
        self._ever_online = False
        self._dropped_at: float | None = None
        self._live = False  # events flow to the pipeline only once the session is set up
        self.status: dict[str, Any] = {}
        self.connects = 0

    # ------------------------------------------------------------------ AgentPort

    @property
    def state(self) -> BackendInfo:
        return self._state

    async def wait_online(self, timeout_s: float) -> BackendInfo:
        """Wait while the link is CONNECTING, up to timeout_s. Returns the state reached."""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_s
        while self._state.state is BackendState.CONNECTING:
            remaining = deadline - loop.time()
            if remaining <= 0:
                break
            self._state_changed.clear()
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(self._state_changed.wait(), remaining)
        return self._state

    def next_turn(self) -> int:
        self._turn_counter += 1
        return self._turn_counter

    async def ask(self, turn: int, text: str, attachments: list[dict[str, str]]) -> str:
        data = await self._call(p.op_ask(turn, text, attachments))
        uid = data.get("turn_uid")
        return uid if isinstance(uid, str) else ""

    async def interrupt(self, turn: int) -> bool:
        data = await self._call(p.op_interrupt(turn))
        return data.get("stopped") is True

    async def confirm(self, question_id: str, approved: bool) -> bool:
        data = await self._call(p.op_confirm(question_id, approved))
        return data.get("applied") is True

    async def steer(self, turn: int, text: str) -> None:
        await self._call(p.op_steer(turn, text))

    async def revoke_all(self) -> None:
        await self._call(p.op_revoke_all())

    async def reset(self, hard: bool) -> None:
        await self._call(p.op_reset(hard))

    # ------------------------------------------------------------------ lifecycle

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.get_running_loop().create_task(self._run(), name="glasses-agent-session")

    async def stop(self) -> None:
        self._stopping = True
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task
            self._task = None
        link, self._link = self._link, None
        if link is not None:
            await link.close()

    def snapshot(self) -> dict[str, object]:
        return {
            "state": str(self._state.state),
            "detail": self._state.detail,
            "api": self._state.api,
            "boot": self._boot,
            "last_seq": self._last_seq,
            "connects": self.connects,
            "socket": str(self._socket_path),
            "running": (self.status.get("running") or {}).get("uid") if isinstance(self.status, dict) else None,
        }

    # ------------------------------------------------------------------ internals

    async def _call(self, op: dict[str, Any]) -> dict[str, Any]:
        if op.get("op") in p.FORBIDDEN_OPS:  # defensive: Glasses never sends OpenValet settings ops
            raise ValueError(f"op {op.get('op')} is not allowed")
        link = self._link
        if link is None or link.closed or self._state.state is not BackendState.ONLINE:
            raise AgentUnavailable(self._state.detail or str(self._state.state))
        try:
            return await link.call(op, self._op_timeout_s)
        except AgentClosed as e:
            raise AgentUnavailable(str(e)) from e

    def _set_state(self, info: BackendInfo) -> None:
        if info == self._state:
            return
        self._state = info
        self._state_changed.set()
        self._log.info("agent.state", extra={"state": str(info.state), "detail": info.detail})
        try:
            self._on_state(info)
        except Exception:
            self._log.exception("agent.on_state_failed")

    async def _run(self) -> None:
        attempt = 0
        while not self._stopping:
            try:
                link = await self._connect_once()
            except asyncio.CancelledError:
                raise
            except _Failure as f:
                info = f.info
                in_grace = self._dropped_at is not None and time.monotonic() - self._dropped_at < self._drop_grace_s
                if info.state is BackendState.OFFLINE and in_grace:
                    info = BackendInfo(BackendState.CONNECTING, _CONNECTING_DETAIL)
                self._set_state(info)
                delay = f.retry_s if f.retry_s is not None else self._backoff[min(attempt, len(self._backoff) - 1)]
                attempt += 1
                if in_grace and self._dropped_at is not None:
                    # make sure the grace expiry is reported even while we back off longer
                    delay = min(delay, max(0.05, self._drop_grace_s - (time.monotonic() - self._dropped_at)))
                await asyncio.sleep(delay)
                continue
            except Exception:
                self._log.exception("agent.connect_error")
                self._set_state(BackendInfo(BackendState.OFFLINE, _OFFLINE_DETAIL))
                await asyncio.sleep(self._backoff[min(attempt, len(self._backoff) - 1)])
                attempt += 1
                continue
            attempt = 0
            await link.wait_closed()
            self._live = False
            if self._link is link:
                self._link = None
            if self._stopping:
                return
            self._log.warning("agent.disconnected", extra={"reason": link.close_reason})
            self._dropped_at = time.monotonic()
            self._set_state(BackendInfo(BackendState.CONNECTING, _CONNECTING_DETAIL))
            await asyncio.sleep(self._backoff[0])

    async def _connect_once(self) -> AgentLink:
        # socket first: when OpenValet's services are stopped both the socket and the token are gone,
        # and that is "offline", not "unauthorized"
        try:
            link = await AgentLink.open(self._socket_path, self._on_raw_event)
        except (FileNotFoundError, ConnectionRefusedError) as e:
            raise _Failure(BackendInfo(BackendState.OFFLINE, _OFFLINE_DETAIL)) from e
        except OSError as e:
            if e.errno in (errno.ENOENT, errno.ECONNREFUSED, errno.ENOTSOCK):
                raise _Failure(BackendInfo(BackendState.OFFLINE, _OFFLINE_DETAIL)) from e
            raise _Failure(BackendInfo(BackendState.OFFLINE, f"Can't open OpenValet's socket ({e.strerror})")) from e
        try:
            token = await asyncio.to_thread(read_voice_token, self._mac_home, self._token_file)
            if token is None:
                raise _Failure(BackendInfo(BackendState.UNAUTHORIZED, _NO_TOKEN_DETAIL))
            return await self._handshake(link, token)
        except BaseException:
            await link.close()
            raise

    async def _handshake(self, link: AgentLink, token: str) -> AgentLink:
        reconnect = self._ever_online
        try:
            hello = await link.call(p.op_hello(token, self._client, self.epoch, self._api), self._op_timeout_s)
        except AgentCallError as e:
            if e.code == "unauthorized":
                raise _Failure(BackendInfo(BackendState.UNAUTHORIZED, _UNAUTHORIZED_DETAIL)) from e
            if e.code == "version_mismatch":
                detail = f"OpenValet's API differs from the adapter's {self._api}"
                raise _Failure(BackendInfo(BackendState.INCOMPATIBLE, detail), self._mismatch_retry_s) from e
            raise _Failure(BackendInfo(BackendState.OFFLINE, f"OpenValet refused the connection ({e.code})")) from e
        except (AgentClosed, TimeoutError) as e:
            raise _Failure(BackendInfo(BackendState.OFFLINE, _OFFLINE_DETAIL)) from e
        del token
        boot = str(hello.get("boot") or "")
        api = str(hello.get("api") or self._api)
        boot_changed = self._boot is not None and boot != self._boot
        if self._boot != boot:
            self._last_seq = None
        self._boot = boot
        mine = f":{self.epoch}:"
        interrupted = [
            str(i.get("uid"))
            for i in hello.get("interrupted") or []
            if isinstance(i, dict) and isinstance(i.get("uid"), str) and mine in i["uid"]
        ]
        try:
            await self._fresh_session_once(link)
            continuity_lost = boot_changed
            after = (boot, self._last_seq) if self._last_seq is not None else None
            self._live = True
            try:
                sub = await link.call(p.op_subscribe(after), self._op_timeout_s)
            except AgentCallError as e:
                if e.code != "gap":
                    raise
                self._log.warning("agent.gap", extra={"boot": boot})
                self._live = False
                continuity_lost = True
                self.status = await link.call(p.op_status(), self._op_timeout_s)
                self._last_seq = None
                self._live = True
                sub = await link.call(p.op_subscribe(None), self._op_timeout_s)
            if self._last_seq is None and isinstance(sub.get("seq"), int):
                self._last_seq = int(sub["seq"])
            self.status = await link.call(p.op_status(), self._op_timeout_s)
            await self._interrupt_orphan(link)
        except AgentCallError as e:
            self._live = False
            raise _Failure(BackendInfo(BackendState.OFFLINE, f"OpenValet refused the setup ({e.code})")) from e
        except (AgentClosed, TimeoutError) as e:
            self._live = False
            raise _Failure(BackendInfo(BackendState.OFFLINE, _OFFLINE_DETAIL)) from e
        self._link = link
        self.connects += 1
        self._ever_online = True
        self._dropped_at = None
        self._log.info("agent.connected", extra={"boot": boot, "api": api, "reconnect": reconnect})
        if reconnect:
            try:
                self._on_resumed(continuity_lost, interrupted)
            except Exception:
                self._log.exception("agent.on_resumed_failed")
        self._set_state(BackendInfo(BackendState.ONLINE, None, api))
        return link

    async def _interrupt_orphan(self, link: AgentLink) -> None:
        """Stop a running agentd turn of this epoch that no open Glasses turn listens to (a lost ask reply)."""
        running = self.status.get("running") if isinstance(self.status, dict) else None
        uid = running.get("uid") if isinstance(running, dict) else None
        if not isinstance(uid, str) or f":{self.epoch}:" not in uid:
            return
        tail = uid.rsplit(":", 1)[-1]
        if not tail.isdigit():
            return
        n = int(tail)
        try:
            owned = self._owns_turn(n) if self._owns_turn is not None else True  # unknown: leave it
        except Exception:
            self._log.exception("agent.owns_turn_failed")
            owned = True
        if owned:
            return
        self._log.info("agent.orphan_interrupt", extra={"turn": n})
        try:
            await link.call(p.op_interrupt(n), self._op_timeout_s)
        except AgentCallError as e:
            self._log.info("agent.orphan_interrupt_failed", extra={"code": e.code})

    def _backend_key(self) -> str:
        """Identifies the agentd a one-time step was applied to (dev and live agentd differ by socket)."""
        return str(self._socket_path.expanduser().resolve())

    async def _fresh_session_once(self, link: AgentLink) -> None:
        """First run only: give Glasses its own Claude session instead of the migrated local one."""
        if not self._fresh:
            return
        state = await asyncio.to_thread(_read_state, self._state_file)
        key = self._backend_key()
        done = state.get("fresh_session_done")
        # keyed by backend; a legacy bare `true` is not trusted, since it may come from a dev agentd
        if isinstance(done, dict) and done.get(key) is True:
            return
        try:
            await link.call(p.op_warm(), max(self._op_timeout_s, 30.0))
            await link.call(p.op_reset(False), self._op_timeout_s)
        except AgentCallError as e:
            self._log.warning("agent.fresh_session_failed", extra={"code": e.code})
            return
        done = state.get("fresh_session_done")
        state["fresh_session_done"] = {**(done if isinstance(done, dict) else {}), key: True}
        await asyncio.to_thread(_write_state, self._state_file, state)
        self._log.info("agent.fresh_session_done")

    def _on_raw_event(self, obj: dict[str, Any]) -> None:
        if obj.get("conv") != p.CONV:
            return  # connection-level notices and other conversations
        boot = obj.get("boot")
        seq = obj.get("seq")
        if not isinstance(boot, str) or not isinstance(seq, int):
            return
        if self._boot is not None and boot != self._boot:
            return
        if self._last_seq is not None and seq <= self._last_seq:
            return  # already applied (replay overlap)
        self._last_seq = seq
        if not self._live:
            return
        ev = p.decode_event(obj)
        if ev is None:
            self._log.debug("agent.event_ignored", extra={"ev": obj.get("ev")})
            return
        if isinstance(ev, InterruptedEv) and f":{self.epoch}:" not in ev.uid:
            return
        self._on_event(ev)


def _read_state(path: Path) -> dict[str, Any]:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def _write_state(path: Path, state: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(state, f)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
