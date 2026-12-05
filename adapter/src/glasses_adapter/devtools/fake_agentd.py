"""A fake agentd on a unix socket: the subset of OpenValet's agentd API 1.3 that Glasses uses.

Used by the tests (scripted through `on_ask` and the helper methods) and by
`glasses-adapter fake-agentd --script demo` to run Glasses without OpenValet. It is written from the
documented API (docs/plan/OPENVALET-INTEGRATION.md) and shares no code with OpenValet.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import os
import re
import secrets
from collections import deque
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

CONV = "voice:local"
MAX_LINE = 1 << 20
REPLAY_MAX = 2000
CLOSING = frozenset({"bad_frame", "hello_required", "unauthorized", "version_mismatch", "slow_client"})

_log = logging.getLogger("glasses_adapter.devtools.fake_agentd")


class _ApiError(Exception):
    def __init__(self, code: str, message: str, data: dict[str, Any] | None = None) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.data = data


@dataclass(eq=False)
class _Conn:
    reader: asyncio.StreamReader
    writer: asyncio.StreamWriter
    epoch: str | None = None
    kind: str | None = None
    bound: bool = False  # voice owner (conversations == ["voice:local"])
    subscribed: bool = False
    closing: bool = False

    def send(self, obj: dict[str, Any]) -> None:
        if self.closing or self.writer.is_closing():
            return
        self.writer.write(json.dumps(obj, separators=(",", ":")).encode() + b"\n")


@dataclass
class FakeTurn:
    turn: int
    epoch: str
    uid: str
    text: str
    attachments: list[dict[str, Any]] = field(default_factory=list)
    finished: bool = False
    stopping: bool = False
    steers: list[str] = field(default_factory=list)


@dataclass
class _Question:
    question_id: str
    turn: FakeTurn
    future: asyncio.Future[str]


class FakeAgentd:
    def __init__(self, socket_path: Path, token: str, api: str = "1.3") -> None:
        self.socket_path = socket_path
        self.token = token
        self.api = api
        self.boot = secrets.token_hex(8)
        self.on_ask: Callable[[dict[str, Any]], Awaitable[None]] | None = None
        self.received: list[dict[str, Any]] = []
        self.paused = False
        self.foreign_busy = False
        self.confirm_window_s = 10.0
        self.voice_grace_s = 3.0
        self._seq = 0
        self._events: deque[dict[str, Any]] = deque(maxlen=REPLAY_MAX)
        self._conns: set[_Conn] = set()
        self._server: asyncio.base_events.Server | None = None
        self._turns: dict[tuple[str, int], FakeTurn] = {}
        self._current: FakeTurn | None = None
        self._question: _Question | None = None
        self._close_mode: str | None = None
        self._tasks: set[asyncio.Task[Any]] = set()
        self._qcounter = 0
        self._voice_epoch: str | None = None
        self.hellos = 0
        self._ask_event = asyncio.Event()

    # ------------------------------------------------------------------ lifecycle

    async def start(self) -> None:
        self.socket_path.parent.mkdir(parents=True, exist_ok=True)
        with contextlib.suppress(FileNotFoundError):
            self.socket_path.unlink()
        self._server = await asyncio.start_unix_server(self._serve, path=str(self.socket_path), limit=MAX_LINE + 1)
        with contextlib.suppress(OSError):
            os.chmod(self.socket_path, 0o600)

    async def stop(self) -> None:
        if self._server is not None:
            self._server.close()
        for c in list(self._conns):
            c.closing = True
            with contextlib.suppress(Exception):
                c.writer.close()
        if self._server is not None:
            with contextlib.suppress(Exception):
                await asyncio.wait_for(self._server.wait_closed(), 2.0)
            self._server = None
        for t in list(self._tasks):
            t.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)
        self._tasks.clear()
        with contextlib.suppress(FileNotFoundError):
            self.socket_path.unlink()

    async def restart(self, new_boot: bool = True) -> None:
        await self.stop()
        if new_boot:
            self.boot = secrets.token_hex(8)
            self._seq = 0
            self._events.clear()
            self._turns.clear()
            self._current = None
            if self._question is not None and not self._question.future.done():
                self._question.future.set_result("expired")
            self._question = None
        await self.start()

    def set_close_mode(self, code: str | None) -> None:
        """The next hello answers with this closing error (unauthorized / version_mismatch)."""
        self._close_mode = code

    def ops(self, name: str) -> list[dict[str, Any]]:
        return [o for o in self.received if o.get("op") == name]

    @property
    def connections(self) -> int:
        return len(self._conns)

    @property
    def current(self) -> FakeTurn | None:
        return self._current if self._current is not None and not self._current.finished else None

    async def wait_for_ask(self, timeout_s: float = 5.0) -> FakeTurn:
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_s
        while True:
            cur = self.current
            if cur is not None:
                return cur
            self._ask_event.clear()
            remaining = deadline - loop.time()
            if remaining <= 0:
                raise TimeoutError("no ask arrived")
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(self._ask_event.wait(), remaining)

    # ------------------------------------------------------------------ scripting helpers

    async def emit(self, ev: dict[str, Any]) -> dict[str, Any]:
        """Emit one conversation event. Fills conv/boot/seq, and turn_uid when `turn` is given."""
        return self._emit(dict(ev))

    def _emit(self, ev: dict[str, Any], epoch: str | None = None) -> dict[str, Any]:
        self._seq += 1
        ev.setdefault("conv", CONV)
        ev["boot"] = self.boot
        ev["seq"] = self._seq
        turn_epoch = epoch
        if isinstance(ev.get("turn"), int):
            t = self._find_turn(ev["turn"], epoch)
            if t is not None:
                ev.setdefault("turn_uid", t.uid)
                turn_epoch = t.epoch
        ev_record = dict(ev)
        ev_record["_epoch"] = turn_epoch
        self._events.append(ev_record)
        for c in list(self._conns):
            if c.subscribed and self._deliverable(ev_record, c):
                c.send(ev)
        return ev

    @staticmethod
    def _deliverable(ev: dict[str, Any], c: _Conn) -> bool:
        epoch = ev.get("_epoch")
        return epoch is None or epoch == c.epoch

    def _find_turn(self, n: int, epoch: str | None = None) -> FakeTurn | None:
        if epoch is not None:
            return self._turns.get((epoch, n))
        if self._current is not None and self._current.turn == n:
            return self._current
        for (_, tn), t in reversed(list(self._turns.items())):
            if tn == n:
                return t
        return None

    async def text(self, turn: FakeTurn, text: str, tool_follows: bool = False) -> None:
        ev: dict[str, Any] = {"ev": "text", "turn": turn.turn, "text": text}
        if tool_follows:
            ev["tool_follows"] = True
        self._emit(ev, turn.epoch)

    async def stream(self, turn: FakeTurn, text: str, delay_s: float = 0.0) -> None:
        for word in re.findall(r"\S+\s*", text):
            if turn.finished or turn.stopping:
                return
            self._emit({"ev": "text", "turn": turn.turn, "text": word}, turn.epoch)
            if delay_s:
                await asyncio.sleep(delay_s)

    async def say(self, turn: FakeTurn, text: str) -> None:
        self._emit({"ev": "say", "turn": turn.turn, "text": text}, turn.epoch)

    async def tool(self, turn: FakeTurn, tool: str, narration: str | None = None) -> None:
        tid = f"toolu_{secrets.token_hex(4)}"
        ev: dict[str, Any] = {"ev": "tool_start", "turn": turn.turn, "tool": tool, "tool_use_id": tid}
        if narration:
            ev["narration"] = narration
        self._emit(ev, turn.epoch)
        self._emit(
            {"ev": "tool_end", "turn": turn.turn, "tool": tool, "tool_use_id": tid, "is_error": False},
            turn.epoch,
        )

    async def ask_confirm(self, turn: FakeTurn, summary: str, target: str = "", question: str | None = None) -> str:
        """Open a safety-gate confirmation and wait for its outcome (approved/denied/expired)."""
        self._qcounter += 1
        qid = f"q_{self._qcounter:04d}"
        fut: asyncio.Future[str] = asyncio.get_running_loop().create_future()
        self._question = _Question(qid, turn, fut)
        ev: dict[str, Any] = {
            "ev": "confirm",
            "turn": turn.turn,
            "question_id": qid,
            "summary": summary,
            "target": target,
        }
        if question:
            ev["question"] = question
        self._emit(ev, turn.epoch)
        try:
            outcome = await asyncio.wait_for(asyncio.shield(fut), self.confirm_window_s)
        except TimeoutError:
            outcome = "expired"
            self._close_question("expired")
        return outcome

    def _close_question(self, outcome: str) -> None:
        q = self._question
        if q is None:
            return
        self._question = None
        if not q.future.done():
            q.future.set_result(outcome)
        self._emit({"ev": "question_closed", "question_id": q.question_id, "outcome": outcome})

    async def done(self, turn: FakeTurn, duration_s: float = 1.0, interrupted: bool = False) -> None:
        if turn.finished:
            return
        turn.finished = True
        data: dict[str, Any] = {"duration_s": duration_s}
        if interrupted:
            data["interrupted"] = True
        self._emit({"ev": "done", "turn": turn.turn, "data": data}, turn.epoch)

    async def error(self, turn: FakeTurn | None, kind: str, message: str = "") -> None:
        ev: dict[str, Any] = {"ev": "error", "kind": kind, "message": message}
        if turn is not None:
            turn.finished = True
            ev["turn"] = turn.turn
        self._emit(ev, turn.epoch if turn else None)

    async def status_event(self, data: dict[str, Any], turn: FakeTurn | None = None) -> None:
        ev: dict[str, Any] = {"ev": "status", "data": data}
        if turn is not None:
            ev["turn"] = turn.turn
        self._emit(ev, turn.epoch if turn else None)

    # ------------------------------------------------------------------ server

    def _spawn(self, coro: Awaitable[Any]) -> None:
        task = asyncio.ensure_future(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        conn = _Conn(reader, writer)
        self._conns.add(conn)
        try:
            while not conn.closing:
                try:
                    line = await reader.readline()
                except (ValueError, asyncio.LimitOverrunError):
                    self._fatal(conn, None, "bad_frame", "A line was longer than 1 MiB.")
                    return
                except (ConnectionError, OSError):
                    return
                if not line:
                    return
                try:
                    obj = json.loads(line)
                    if not isinstance(obj, dict):
                        raise ValueError
                except ValueError:
                    self._fatal(conn, None, "bad_frame", "That was not a valid frame.")
                    return
                req_id = obj.get("id") if isinstance(obj.get("id"), int) else None
                self.received.append(obj)
                if conn.kind is None and obj.get("op") != "hello":
                    self._fatal(conn, req_id, "hello_required", "Send hello first.")
                    return
                try:
                    data = await self._dispatch(conn, obj)
                except _ApiError as e:
                    if e.code in CLOSING:
                        self._fatal(conn, req_id, e.code, e.message)
                        return
                    err: dict[str, Any] = {"id": req_id, "ok": False, "code": e.code, "error": e.message}
                    if e.data is not None:
                        err["data"] = e.data
                    conn.send(err)
                    continue
                if isinstance(data, _Subscribed):
                    conn.send({"id": req_id, "ok": True, "data": data.data})
                    for ev in data.replay:
                        if self._deliverable(ev, conn):
                            conn.send({k: v for k, v in ev.items() if k != "_epoch"})
                    conn.subscribed = True
                else:
                    conn.send({"id": req_id, "ok": True, "data": data})
                with contextlib.suppress(ConnectionError, OSError):
                    await writer.drain()
        finally:
            self._conns.discard(conn)
            conn.closing = True
            with contextlib.suppress(Exception):
                writer.close()
            if conn.bound and conn.epoch is not None:
                self._spawn(self._voice_grace(conn.epoch))

    def _fatal(self, conn: _Conn, req_id: int | None, code: str, message: str) -> None:
        conn.send({"id": req_id, "ok": False, "code": code, "error": message})
        conn.closing = True
        with contextlib.suppress(Exception):
            conn.writer.close()

    async def _voice_grace(self, epoch: str) -> None:
        await asyncio.sleep(self.voice_grace_s)
        if any(c.bound and c.epoch == epoch for c in self._conns):
            return
        cur = self.current
        if cur is not None and cur.epoch == epoch:
            cur.stopping = True
            await self.done(cur, 0.0, interrupted=True)

    async def _dispatch(self, conn: _Conn, op: dict[str, Any]) -> Any:
        name = op.get("op")
        if name == "hello":
            return self._hello(conn, op)
        if name in (
            "ask",
            "steer",
            "interrupt",
            "confirm",
            "revoke_all",
            "reset",
            "warm",
            "status",
            "subscribe",
        ):
            if op.get("conv") != CONV:
                raise _ApiError("forbidden_conversation", "This client did not open that conversation.")
            if name in ("ask", "steer", "interrupt") and not conn.bound:
                raise _ApiError("forbidden_conversation", "This client did not open that conversation.")
        if name == "subscribe":
            return self._subscribe(op)
        if name == "status":
            return self._status()
        if name == "ask":
            return self._ask(conn, op)
        if name == "interrupt":
            return await self._interrupt(conn, op)
        if name == "confirm":
            return self._confirm(op)
        if name == "revoke_all":
            if self._question is not None:
                self._close_question("denied")
            return {}
        if name == "steer":
            t = self._find_turn(int(op.get("turn", -1)), conn.epoch)
            if t is None:
                raise _ApiError("bad_args", "There is no such turn.")
            t.steers.append(str(op.get("text", "")))
            return {"accepted": True}
        if name == "reset":
            if op.get("hard") and self.current is not None:
                cur = self.current
                cur.stopping = True
                await self.done(cur, 0.0, interrupted=True)
            return {}
        if name == "warm":
            return {}
        if name in ("voice_settings", "set_name", "set_language", "stop_other", "sleep", "handoff"):
            return {}
        raise _ApiError("unknown_op", f"Unknown op {name!r}.")

    def _hello(self, conn: _Conn, op: dict[str, Any]) -> dict[str, Any]:
        self.hellos += 1
        if conn.kind is not None:
            raise _ApiError("bad_args", "hello was already done on this connection.")
        mode, self._close_mode = self._close_mode, None
        if mode == "version_mismatch" or op.get("api") != self.api:
            raise _ApiError("version_mismatch", f"agentd speaks API {self.api} but this client speaks {op.get('api')}.")
        if mode == "unauthorized" or op.get("token") != self.token:
            raise _ApiError("unauthorized", "That token is not known to this Mac.")
        epoch = op.get("client_epoch")
        if not isinstance(epoch, str) or not epoch:
            raise _ApiError("bad_args", "client_epoch: must not be empty")
        convs = op.get("conversations") or []
        if any(c != CONV for c in convs):
            raise _ApiError("forbidden_conversation", "A voice client may not use one of those conversations.")
        conn.kind = "voice"
        conn.epoch = epoch
        conn.bound = CONV in convs
        if conn.bound and self._voice_epoch != epoch:
            prev = self._voice_epoch
            self._voice_epoch = epoch
            cur = self.current
            if prev is not None and cur is not None and cur.epoch != epoch:
                cur.stopping = True
                self._spawn(self.done(cur, 0.0, interrupted=True))
        return {
            "api": self.api,
            "server": "fake-agentd/1",
            "kind": "voice",
            "boot": self.boot,
            "conversations": [CONV] if conn.bound else [],
            "interrupted": [],
        }

    def _subscribe(self, op: dict[str, Any]) -> _Subscribed:
        after = op.get("after")
        if after is None:
            return _Subscribed({"boot": self.boot, "seq": self._seq}, [])
        boot = after.get("boot") if isinstance(after, dict) else None
        seq = after.get("seq") if isinstance(after, dict) else None
        oldest = self._events[0]["seq"] if self._events else self._seq + 1
        if boot != self.boot or not isinstance(seq, int) or seq > self._seq or seq + 1 < oldest:
            raise _ApiError("gap", "Those events are gone.", {"boot": self.boot, "oldest_seq": oldest})
        return _Subscribed({"boot": self.boot, "seq": self._seq}, [e for e in self._events if e["seq"] > seq])

    def _status(self) -> dict[str, Any]:
        cur = self.current
        out: dict[str, Any] = {
            "conv": CONV,
            "alive": True,
            "session_title": "",
            "paused": "",
            "unacked": [],
            "loop_lag_ms_p99": 0.0,
        }
        if cur is not None:
            out["running"] = {"uid": cur.uid, "text": cur.text[:80], "minutes": 0}
        if self._question is not None:
            out["question"] = {"question_id": self._question.question_id, "kind": "confirm", "text": ""}
        return out

    def _ask(self, conn: _Conn, op: dict[str, Any]) -> dict[str, Any]:
        if self.paused:
            raise _ApiError("paused", "This chat is paused.")
        cur = self.current
        if self.foreign_busy or (cur is not None and not cur.stopping):
            raise _ApiError("busy", "A task is already running here.")
        turn = op.get("turn")
        text = op.get("text")
        if not isinstance(turn, int) or not isinstance(text, str):
            raise _ApiError("bad_args", "turn and text are required")
        atts = op.get("attachments") or []
        for a in atts:
            if not isinstance(a, dict) or a.get("kind") not in ("image", "document") or not a.get("path"):
                raise _ApiError("bad_args", "attachments: bad entry")
        assert conn.epoch is not None
        key = (conn.epoch, turn)
        if key in self._turns:
            raise _ApiError("bad_args", "That turn number was already used.")
        uid = f"{self.boot}:{CONV}:{conn.epoch}:{turn}"
        t = FakeTurn(turn=turn, epoch=conn.epoch, uid=uid, text=text, attachments=list(atts))
        self._turns[key] = t
        self._current = t
        self._ask_event.set()
        if self.on_ask is not None:
            hook = self.on_ask
            payload = {
                "turn": turn,
                "text": text,
                "epoch": conn.epoch,
                "uid": uid,
                "attachments": list(atts),
                "fake_turn": t,
            }
            self._spawn(_guarded(hook(payload)))
        return {"turn_uid": uid}

    async def _interrupt(self, conn: _Conn, op: dict[str, Any]) -> dict[str, Any]:
        n = op.get("turn")
        if not isinstance(n, int):
            raise _ApiError("bad_args", "turn is required for voice")
        t = self._turns.get((conn.epoch or "", n))
        if t is None or t.finished:
            return {"stopped": False}
        t.stopping = True
        if self._question is not None and self._question.turn is t:
            self._close_question("denied")
        await self.done(t, 0.0, interrupted=True)
        return {"stopped": True}

    def _confirm(self, op: dict[str, Any]) -> dict[str, Any]:
        q = self._question
        if q is None or q.question_id != op.get("question_id"):
            raise _ApiError("stale_question", "That question is no longer open.")
        self._close_question("approved" if op.get("approved") is True else "denied")
        return {"applied": True}


@dataclass
class _Subscribed:
    data: dict[str, Any]
    replay: list[dict[str, Any]]


async def _guarded(coro: Awaitable[None]) -> None:
    try:
        await coro
    except asyncio.CancelledError:
        raise
    except Exception:
        _log.exception("fake_agentd.script_failed")


# ----------------------------------------------------------------------------- demo script

_NOTE_RE = re.compile(r"\n\n\[Glasses:.*\]\s*$", re.S)


def demo_script(fake: FakeAgentd, word_delay_s: float = 0.06) -> Callable[[dict[str, Any]], Awaitable[None]]:
    """Streams "I heard: <text>. Photo: yes/no." word by word, narrates a Read for photos,
    and raises a confirm when the question contains "send"."""

    async def on_ask(info: dict[str, Any]) -> None:
        turn: FakeTurn = info["fake_turn"]
        raw: str = info["text"]
        transcript = _NOTE_RE.sub("", raw).strip()
        photo_match = re.search(r"the photo at (\S+?\.jpg)", raw)
        photo = "no"
        if photo_match:
            await fake.tool(turn, "Read", "Looking at the photo")
            await asyncio.sleep(0.3)
            path = Path(photo_match.group(1))
            if not await asyncio.to_thread(path.exists):
                await asyncio.sleep(1.0)
            photo = "yes" if await asyncio.to_thread(path.exists) else "missing"
        await fake.stream(turn, f"I heard: {transcript.rstrip('.?!')}. Photo: {photo}. ", word_delay_s)
        if "send" in transcript.lower() and not turn.stopping:
            outcome = await fake.ask_confirm(
                turn, "Send the demo message", "demo contact", "Send the demo message to your demo contact?"
            )
            if turn.stopping:
                return
            if outcome == "approved":
                await fake.stream(turn, "Done, the demo message is sent.", word_delay_s)
            else:
                await fake.stream(turn, "Okay, I did not send it.", word_delay_s)
        if not turn.stopping:
            await fake.done(turn, 1.0)

    return on_ask


def _load_or_create_token(token_file: Path) -> str:
    if token_file.exists():
        token = token_file.read_text(encoding="utf-8").strip()
        if len(token) >= 32:
            return token
    token = secrets.token_hex(32)
    token_file.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd = os.open(token_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(token + "\n")
    return token


async def serve_fake(socket_path: Path, token_file: Path, script: str) -> None:
    """Run a fake agentd until cancelled. The token file is created (0600) if missing."""
    token = await asyncio.to_thread(_load_or_create_token, token_file)
    fake = FakeAgentd(socket_path, token)
    if script == "demo":
        fake.on_ask = demo_script(fake)
    elif script != "none":
        raise ValueError(f"unknown script {script!r}")
    await fake.start()
    _log.info("fake_agentd.listening", extra={"socket": str(socket_path), "script": script, "boot": fake.boot})
    try:
        await asyncio.Event().wait()
    finally:
        await fake.stop()
