# Glasses: design plan (v1, adapter architecture)

Status: rewritten 2026-12-05 after the user's decision to **use OpenValet's backend as-is and make Glasses just an adapter**. It replaces the earlier relay/MCP plan. That plan's Android design and the review-round-1 fixes (`REVIEW-1.md`) carry over where they still apply; its relay, MCP and adapter-side TTS parts are gone.
- Wire contract: `protocol/PROTOCOL.md` + `protocol/schemas/*.schema.json`. This plan never redefines it.
- OpenValet facts (agentd API 1.3, file:line evidence): `docs/plan/OPENVALET-INTEGRATION.md`.
- Folder and engineering rules: `/CLAUDE.md`.

Flow: Ray-Ban Meta glasses (camera via Meta DAT, mic/speakers as a Bluetooth headset) → **Glasses** Android app (Galaxy M13, Android 12–14, arm64) → home Wi-Fi → **Glasses Adapter** (Python on the Mac) → **OpenValet** agentd over its private unix socket (Claude agent loop, tools, memory, safety gate) → streamed sentences back → phone TTS → glasses speakers.

---

## 0. Decisions

### 0.1 Architecture decisions
| Topic | Decision | Why |
|---|---|---|
| Brain | **OpenValet agentd, unchanged.** Glasses connects as a `voice` client on conversation `voice:local` with the token macsvc already writes (`~/.mac-agent/run/voice-token`). | Zero OpenValet changes (integration §12.1). `voice` can ask, has `confirm`, spoken-style answers, `say` and narration. `chat` needs a token that is never on disk; `app` cannot ask. |
| OpenValet changes | **None.** No `docs/plan/openvalet.patch` is written. | The frame goes in the ask text (agentd ignores `attachments` today); the voice token is on disk; dev mode has `dev-tokens.json`. The optional attachment patch (integration §12.4) is not needed. |
| Adapter language | **Python 3.12 + asyncio, managed by uv**, one runtime dependency: **aiohttp** (HTTP routes, WebSocket server and test client in one library). | Matches OpenValet's stack and its reference client behaviour. Glasses writes its **own** small agentd client from the documented API and never imports OpenValet code. |
| Folder | `backend/` is renamed to **`adapter/`** ("Glasses Adapter", package `glasses_adapter`, CLI `glasses-adapter`). | |
| Phone ⇄ Mac protocol | Kept: authenticated WebSocket + `PUT /v1/frames/{turn_id}`, resume by `seq`, idempotent by `turn_id`, port 7717, bearer token, pairing URI. Still `protocol: 1` (nothing shipped). | Reviewed and sound; only the far side changed. |
| Removed from the protocol | MCP channel contract, `view_image`/`reply`/`progress` tools, `claude_state`, `progress`, reply audio URLs, `GET /v1/audio`, adapter-side TTS (`say`, ElevenLabs). | They served Claude Code channels. |
| Added to the protocol | `speak` (streamed sentences), `confirm` / `answer` / `confirm_closed` (safety gate by voice), `status` states from agent events, `backend_state` + `E_BACKEND_*` / `E_AGENT` / `E_INTERRUPTED` errors, `reset`. | What OpenValet adds. |
| Frame delivery to the agent | Adapter writes the JPEG atomically to `~/.mac-agent/workspace/glasses/frames/<turn_id>.jpg` and names that path in the ask text. **The ask never waits for the upload**: the path is deterministic, and the agent reads it seconds later. | Inside the voice brain's cwd, so `Read` needs no escalation and the gate allows it (integration §6). |
| First audible output | Adapter segments OpenValet's text deltas into sentences and sends each one at once; phone TTS speaks them in order. | No "wait for the full answer". |
| Safety gate | `confirm` event → phone speaks the prompt and auto-listens; the transcript goes back as `answer`; the adapter classifies yes / no / change / stop and calls agentd `confirm` (+ `steer` / cancel sequence). | Must fit OpenValet's fixed 10 s voice window. |
| v1 Android scope | Phone STT (`SpeechRecognizer`, SCO mic when the glasses are connected), phone TTS, push-to-talk on screen + notification + BT media button, DAT camera stream with photo and phone-camera fallback, Developer Mode (application ID `0`). | Tight enough to build in one pass. |
| Dropped from v1 Android | DAT speech (`mwdat-speech`), DAT inputs (`mwdat-inputs`), MockDeviceKit, Media3/ExoPlayer (no audio URLs any more). | Scope; phone STT/TTS cover it. |
| Toolchain | AGP 8.11.1, Kotlin 2.2.21, Gradle wrapper **8.14.3** (generated with brew Gradle 9.9.3 in an empty temp dir), JDK 17, compile/target 35, min 29. | Unchanged from review round 1. |

### 0.2 Decisions that need the user (open, none blocks v1)
- **D1. OpenValet voice app in `remote` brain mode.** Today `brain.mode = "local"`, so OpenValet's own voice app never holds `voice:local` and there is no conflict. If it is switched to `remote`, Glasses and it share one session: a hello from either interrupts the other's running turn, and asks get `busy` (Glasses says "Your Mac is busy…"). The clean fix is a dedicated `glasses:main` conversation in agentd (integration §12.5), which is an OpenValet change. Deferred until needed.
- **D2. Auto-start the adapter** with a LaunchAgent (phase 2). v1: `scripts/start-adapter.sh`.
- **D3. QR pairing and a status page** (phase 2). v1: USB deep link + manual entry, bearer `GET /v1/status`.

### 0.3 What carried over from review round 1
Kept: pairing via explicit `dev.openvalet.glasses.PAIR` intent + confirm screen (#3, #15, #20); FGS permission/type handling (#5, #25); no `MediaButtonReceiver` (#4); photo fallback only while streaming (#6); on-device recognizer fallback (#8); Samsung `MODE_IN_COMMUNICATION` for SCO (#13); kotlinx forward compatibility (#11); coroutines-test + MockWebServer (#12); 429 lockout semantics (#14); per-IP frame rate limit (#29); classification order and "rejection replaces ack" (#30); glasses drop mid-turn (#31); frame bytes kept for re-PUT (#22); gateway lifecycle (#23); settings per turn + off-main SDK init (#24); token rotation closes sockets 4401 (#26); handlers never kill the process (#27); trigger sources defined (#33).
Obsolete with the relay: #1, #9, #16, #18, #19, #21, #32 (MCP/stdio/permission prompts), #2 (DAT speech, dropped from v1), #7, #10, #28 (Bun/`say` audio).

---

## 1. Goals and non-goals

**Goals**
1. Ask at the glasses, hear OpenValet's answer. Target: first audible word ≈ 2.5–3.5 s after end of speech (dominated by Claude's first sentence); adapter + LAN add < 50 ms.
2. **Async first.** Frame capture/encode/upload overlap STT; ask is never delayed by the frame; the answer is spoken sentence by sentence while it streams; every wait has a limit.
3. **Glasses is only an adapter.** All intelligence, tools, memory and safety rules stay in OpenValet. Glasses never edits OpenValet's repo or settings.
4. Clean separation: `protocol/` (contract), `adapter/` (Mac), `android/` (app), `scripts/` (ops). Domain logic on both sides lives in a pure `core/` tested with fakes.
5. Testable without glasses (phone camera + phone mic) and without OpenValet (the adapter ships a fake agentd used by tests and by `start-adapter.sh --fake-agentd`).

**Non-goals for v1:** iPhone, video, TLS, remote networks, multi-user tokens, Play Store, OpenValet scheduled-task notifications on the glasses, DAT speech/inputs, adapter-side TTS.

---

## 2. Architecture summary

```
┌──────── Galaxy M13: Glasses app ────────────────────────┐          ┌──────── Mac: Glasses Adapter (python -m glasses_adapter) ────────┐        ┌── OpenValet (launchd macsvc) ──┐
│ glasses/ DAT camera ─ LatestFrameBuffer ─ encoder    │  PUT     │ http/frames ─▶ core/frames ─▶ ~/.mac-agent/workspace/   │        │                                │
│          FrameSources (stream │ photo │ phone cam)   │ ───────▶ │                                glasses/frames/<T>.jpg ◀─────┼─ Read ─┤ agentd  (agent.sock, NDJSON)    │
│ audio/   SCO route, SpeechRecognizer, TTS, earcons,  │  WS      │ ws/hub ─▶ core/pipeline ─▶ agent/session ─ agent/link ───┼──unix─▶│  voice:local → Claude agent    │
│          media-button triggers                        │ ◀──────▶ │            ▲   │  speech segmenter, confirm classifier   │ ◀──────┤  loop, tools, memory, gate     │
│ core/    Reducer + Orchestrator actor + TurnRunner +  │          │            │   └─ turns, timers, replay              │ events │                                │
│          SpeechQueue                                  │          │ auth/ token+guard  storage/sweeper  log.py              │        └────────────────────────────────┘
│ net/     AdapterClient (WS, resume, retries)          │          └──────────────────────────────────────────────────────────┘
│ service/ FGS; ui/ Compose; settings/                  │
└───────────────────────────────────────────────────────┘
```

### 2.1 One turn, end to end
| t | Phone | Adapter | OpenValet |
|---|---|---|---|
| 0 | Trigger. In parallel: route SCO + start STT; capture frame → encode → `PUT /v1/frames/T` | writes `<frames>/T.jpg` atomically (thread) | |
| ~1.5 s | STT final → `ask{T, has_frame}` at once; release SCO | `ack` in the same step; `ask{turn n, text + path note}` | `{turn_uid}` → adapter sends `status started` |
| | | `tool_start{Read, "Looking at the photo"}` → `status tool` + `speak narration` | agent reads the frame |
| ~2.8 s | speaks chunk 0 immediately | `text` deltas → segmenter → `speak{T,1,"That's a bottle of olive oil."}` | streaming |
| | (if confirm) speaks prompt, listens, `answer{"yes"}` | `confirm{approved:true}` | gate continues |
| | speaks remaining chunks, then Ready | `done` → `reply{text, chunks}` | |

### 2.2 Folder map (owners in §11)
```
protocol/  PROTOCOL.md, schemas/ (examples = shared fixtures)             (frozen for v1; owned by this plan)
adapter/   Glasses Adapter, Python 3.12 + uv                                 (WP1)
android/   Glasses app: Gradle, root, core/ net/ settings/ service/ ui/      (WP2)
           glasses/ audio/                                                (WP3)
scripts/, README.md, docs/architecture.html                               (WP4)
```

---

## 3. Concurrency model

### 3.1 Adapter (one process, one asyncio event loop)
1. **Nothing blocks the loop.** File writes (`FrameStore.put`, token/state files) run in `asyncio.to_thread`. Sockets are asyncio streams. No `time.sleep`, no sync subprocess after startup (`lan_addresses()` runs once in a thread for the startup log).
2. **Long-lived tasks:** aiohttp server; `AgentSession` supervisor (connect → hello → subscribe → status, backoff on failure) and its `AgentLink` reader; one writer task per phone connection; the sweeper (every 5 min); the token watcher (mtime poll, 1 s).
3. **Synchronous handlers for ordering.** `Pipeline.on_ask`, `on_cancel`, `on_answer` and `on_agent_event` never `await`. Phone-bound messages are enqueued on the device's bounded queue (`Hub.send_to`, non-blocking), so `ack` goes out in the same step as the ask, and `speak` order equals event order.
4. **agentd ops run through one `OpChain`** (a single worker draining an `asyncio.Queue` of coroutine factories). Issue order is therefore deterministic ("interrupt old turn → ask new turn", "confirm false → revoke_all → interrupt"); agentd additionally runs ops on one connection strictly in order. `ask` returns at once in agentd, so the chain never holds for long. Each op has a 10 s timeout.
5. **One persistent agentd connection**, independent of phone connections (agentd interrupts a voice turn 3 s after its last voice connection closes). Events are dispatched in stream order; `(boot, seq)` of the last applied event is tracked and resumed with `subscribe.after`.
6. **Bounded everything:** WS message 64 KiB; per-device send queue 256 (overflow → close 1013); replay 500 messages / 10 min; turn registry 200 / 15 min; frames dir newest 20 / 1 h; agentd line 1 MiB.
7. **Timers** use `loop.call_later` and are cancelled on terminal states; soft/turn timers pause while a confirm is open. `Clock` is injected for timestamps; tests use short timeouts from `Config`.
8. **Errors never kill the process.** Each handler body is wrapped: an unexpected exception fails only its turn with `E_INTERNAL` and is logged. Exit triggers are SIGINT/SIGTERM/SIGHUP only.
9. **Graceful shutdown:** stop accepting, close sockets 1001, cancel timers, close the agentd connection (OpenValet then interrupts any running Glasses turn after its grace), wait ≤ 2 s, exit 0; a 3 s hard timer forces exit.

### 3.2 Android
- **Scopes.** `applicationScope = SupervisorJob + Default`. `serviceScope` = the foreground service's `lifecycleScope`, holding the orchestrator actor on `core = Default.limitedParallelism(1)`, the glasses session loop, the adapter supervisor, the trigger merge, and `turnScope` (one at a time, owned by `TurnRunner`).
- **Actor.** Adapters call `orchestrator.send(event)` (non-suspending `trySend` into an unlimited channel). The loop runs pure `reduce(state, event, cfg)` and hands effects to `TurnRunner`, which **launches** each effect and never suspends the loop, so Interrupt is never stuck behind an upload or an utterance.
- **Turn pipeline.** On `BeginTurn(T)`, `TurnRunner` launches in parallel: (1) `route.acquireInput()` → `stt.listen()` (partials → UI); (2) `frames.select()` → `capture()` → `adapter.uploadFrame(T)`; `hasFrame = select() != null` decided synchronously; (3) `adapter.connectNow()` if the link is down. On `SttFinal`: release the route, `adapter.ask(...)` (never waits for capture or upload).
- **Speech queue.** Each turn has a `SpeechQueue` (pure, in `core/`) and one speaker coroutine that speaks items in `index` order through `SpeechOutput.speak` (suspends per utterance). `EnqueueSpeech` adds to it at once. On `ListenForConfirm` the current utterance is cancelled and re-queued at the head, the queue pauses, the prompt is spoken, then STT listens; the queue resumes on `SendAnswer`/`StopConfirmListening`. After `ExpectChunks(T, n, text)`, the runner emits `SpeechDrained(T)` once items `0..n-1` are done (or speaks `text` first if `n == 0`).
- **Settings are read per turn** (`StateFlow<GlassesSettings>` → `SessionConfig` at `BeginTurn`).
- **Stale events are ignored** (every event carries `turnId`). Cancel = `turnScope.cancel()`: stops STT, upload, speech and route in one call.
- **Frames.** The DAT `videoStream` collector copies into a lock-free triple buffer (NV12→NV21 during the copy); JPEG is encoded only when a turn asks, on `Default`; only the newest frame is kept.
- **Main thread** handles only Compose, `SpeechRecognizer` calls and `TextToSpeech` calls (each < 1 ms). JPEG encode on Default; OkHttp async calls wrapped as suspend functions.
- **Errors.** Each turn job catches its own exceptions (rethrowing `CancellationException`) and converts them into events; a `CoroutineExceptionHandler` on `serviceScope` logs leftovers.

---

## 4. Protocol artefacts (written with this plan)
`protocol/PROTOCOL.md` + 23 schemas: `common`; phone→adapter `hello`, `ask`, `cancel`, `answer`, `reset`, `ping`, union `client_message`; adapter→phone `welcome`, `ack`, `status`, `speak`, `confirm`, `confirm_closed`, `reply`, `error`, `pong`, `backend_state`, union `server_message`; HTTP `http_health_response`, `http_frame_put_response`, `http_error`; `pairing`. All examples pass Draft 2020-12 validation (checked with `jsonschema` 4.x), and selected negatives fail.
- Adapter tests validate every example **and** every payload built by `core/wire.py` against the schemas.
- Android decodes each example with kotlinx.serialization and re-encodes it (`ProtocolModelsTest`), from `protocol/schemas` added as a test resource dir.

---

## 5. Adapter (WP1): every file

`adapter/` — Python ≥ 3.12 (`.python-version` = `3.12`), uv project, src layout. Runtime dependency: `aiohttp>=3.11,<4`. Dev group: `pytest>=8`, `pytest-asyncio>=0.24`, `jsonschema>=4.23`, `ruff>=0.8`, `mypy>=1.13`. No other runtime dependency; never imports anything from OpenValet.

**Layering rule:** `core/` imports only the standard library and `core/*` (no aiohttp, no `agent/`, `http/`, `ws/`). `agent/` implements `core.ports.AgentPort`; `ws/` implements `core.ports.ClientSink`; `app.py` is the only place they meet.

### 5.1 Project files
| Path | Content |
|---|---|
| `pyproject.toml` | `[project] name="glasses-adapter"`, `version="0.1.0"`, `requires-python=">=3.12"`, deps above; `[project.scripts] glasses-adapter = "glasses_adapter.__main__:main"`; `[build-system]` hatchling; `[dependency-groups] dev = [...]`; `[tool.pytest.ini_options] asyncio_mode="auto"`, `testpaths=["tests"]`; `[tool.ruff] line-length=110, target-version="py312"` with `select=["E","F","I","UP","B","ASYNC"]`; `[tool.mypy] strict=true, packages=["glasses_adapter"]` |
| `uv.lock` | committed |
| `.python-version` | `3.12` |
| `.env.example` | documents every `GLASSES_*` variable (§5.9). `scripts/start-adapter.sh` sources `adapter/.env` if present (git-ignored) |

### 5.2 Package root `src/glasses_adapter/`
| Path | Responsibility | Public API |
|---|---|---|
| `__init__.py` | versions | `__version__ = "0.1.0"`, `PROTOCOL = 1` |
| `__main__.py` | CLI: `serve` (default), `pair [--rotate] [--uri-only]`, `fake-agentd --socket PATH --token-file PATH [--script demo]` | `main(argv: list[str] \| None = None) -> int` |
| `app.py` | wiring only: load config, logging, token, `FrameStore`, `TurnRegistry`, `Hub`, `AgentSession`, `Pipeline`, aiohttp app, sweeper, token watcher, signals, shutdown | `async def start_adapter(cfg: Config, *, clock: Clock \| None = None) -> AdapterHandle`; `@dataclass class AdapterHandle: port: int; hub: Hub; agent: AgentSession; pipeline: Pipeline; async def stop(self, reason: str) -> None`; `def serve(cfg: Config) -> int` (runs the loop until a signal) |
| `config.py` | the **only** reader of `os.environ`; validates and returns one readable error listing every bad variable; expands `~`; resolves `MAC_HOME` | `@dataclass(frozen=True) class Config` (fields = §5.9); `def load_config(env: Mapping[str, str] = os.environ) -> Config`; `class ConfigError(ValueError)`; `def redacted(cfg: Config) -> dict[str, object]` |
| `log.py` | JSON lines on **stderr**; redacts keys matching `token\|authorization\|secret` and any 43-char base64url or 64-hex string; truncates long text; transcripts only at `debug`; ring of the last 300 records for `/v1/status` | `def setup_logging(level: str) -> None`; `def get_logger(name: str) -> logging.Logger`; `def recent() -> list[dict[str, object]]` |

### 5.3 `core/` (pure)
| Path | Responsibility | Public API |
|---|---|---|
| `core/ids.py` | ids | `def new_id() -> str` (UUIDv7, hand-rolled: 48-bit ms + random); `def is_id(s: str) -> bool` (`^[A-Za-z0-9_-]{8,64}$`); `def new_epoch() -> str` (`secrets.token_hex(16)`) |
| `core/clock.py` | time | `class Clock(Protocol): def now_ms(self) -> int; def monotonic(self) -> float`; `class SystemClock` |
| `core/ports.py` | contracts between core and the outside | `class BackendState(StrEnum)`: CONNECTING, ONLINE, OFFLINE, UNAUTHORIZED, INCOMPATIBLE; `@dataclass(frozen=True) class BackendInfo: state; detail: str \| None = None; api: str \| None = None`; agent events (frozen dataclasses, all with `boot: str, seq: int`): `TextEv(turn, text, tool_follows: bool)`, `SayEv(turn, text)`, `ToolStartEv(turn, tool, narration: str \| None)`, `ConfirmEv(turn, question_id, summary, target, question: str \| None)`, `QuestionClosedEv(question_id, outcome: str)`, `StatusEv(turn: int \| None, data: dict)`, `DoneEv(turn, duration_s: float, interrupted: bool)`, `ErrorEv(turn: int \| None, kind: str, message: str)`, `InterruptedEv(uid: str)`; `AgentEvent = Union[...]`; `class AgentCallError(Exception): code: str; message: str`; `class AgentPort(Protocol)`: `state: BackendInfo`, `async def wait_online(self, timeout_s: float) -> BackendInfo`, `def next_turn(self) -> int`, `async def ask(self, turn: int, text: str, attachments: list[dict[str, str]]) -> str` (turn_uid), `async def interrupt(self, turn: int) -> bool`, `async def confirm(self, question_id: str, approved: bool) -> bool` (applied), `async def steer(self, turn: int, text: str) -> None`, `async def revoke_all(self) -> None`, `async def reset(self, hard: bool) -> None`; `class ClientSink(Protocol)`: `def send_to(self, device_id: str, payload: dict[str, object]) -> None`, `def broadcast(self, payload: dict[str, object]) -> None` |
| `core/wire.py` | phone message parsing (PROTOCOL §2.1 classification order) and adapter payload builders (no `seq`; the hub adds it) | `@dataclass` `Hello`, `Ask`, `Cancel`, `Answer`, `Reset`, `Ping`; `ClientMessage = Union[...]`; `@dataclass class ParseError: code: str; message: str; turn_id: str \| None`; `def parse_client_message(text: str, max_ask_chars: int = 2000) -> ClientMessage \| ParseError`; builders returning `dict[str, object]`: `welcome(session_id, resume, replayed, backend, limits)`, `ack(turn_id, duplicate)`, `status(turn_id, state, tool=None, text=None)`, `speak(turn_id, index, text, source)`, `confirm(turn_id, question_id, prompt, summary, target, expires_in_ms)`, `confirm_closed(turn_id, question_id, outcome)`, `reply(turn_id, text, chunks, interrupted, duration_ms=None)`, `error(code, message, retryable, turn_id=None, agent_kind=None)`, `pong(nonce)`, `backend_state(backend)`; `def backend_dict(b: BackendInfo) -> dict[str, object]` |
| `core/speech.py` | turns streamed text into speakable sentence chunks | `def to_speakable(text: str) -> str` (strips markdown emphasis/headings/bullets/links, drops fenced code, URLs → "a link", collapses whitespace); `class SentenceSegmenter: def feed(self, delta: str) -> list[str]; def flush(self) -> list[str]; def reset(self) -> None`. Rules: a sentence ends at `.`/`!`/`?`/`…` followed by whitespace, or at a `\n` block break; never inside decimals (`3.5`) or after common abbreviations (`Mr.`, `Dr.`, `e.g.`, `i.e.`, `vs.`, `St.`); the **first** chunk is released as soon as one sentence completes; later sentences shorter than 40 chars are merged with the next one when it is already complete; a run over 240 chars without an end is cut at the last `,`/`;`/`:`/space; each chunk passes `to_speakable` and is dropped if empty; ≤ 600 chars |
| `core/confirm.py` | yes/no classification and prompt text (Glasses's own word lists, PROTOCOL §9.6) | `Decision = Literal["yes", "no", "change", "stop"]`; `def classify(text: str) -> Decision`; `def prompt_for(question: str \| None, summary: str) -> str` (question if present, else `"{summary}, shall I go ahead?"`, made speakable) |
| `core/prompt.py` | ask text with the frame note (PROTOCOL §9.3, verbatim) | `def build_ask_text(transcript: str, frame_path: Path \| None) -> str`; `FRAME_NOTE`, `NO_FRAME_NOTE` |
| `core/turns.py` | turn records (LRU 200, TTL 15 min); checked transitions per PROTOCOL §8.1 | `class TurnPhase(StrEnum)`: RECEIVED, SUBMITTING, STARTED, CONFIRMING, DONE, CANCELLED, FAILED; `@dataclass class OpenQuestion: question_id: str; received_mono: float`; `@dataclass class Turn: turn_id; device_id; text; has_frame; phase; agent_turn: int \| None; chunks: int; answer: list[str]; question: OpenQuestion \| None; terminal: dict \| None; created_ms; last_event_mono; last_spoken_mono`; `class TurnRegistry: def open(self, ask: Ask, device_id: str, now_ms: int) -> tuple[Turn, bool]; def get(self, turn_id: str) -> Turn \| None; def by_agent_turn(self, n: int) -> Turn \| None; @property def active(self) -> Turn \| None; def transition(self, t: Turn, to: TurnPhase) -> bool; def finish(self, t: Turn, terminal: dict, phase: TurnPhase) -> None; def sweep(self, now_ms: int) -> int` |
| `core/frames.py` | frame files in OpenValet's voice workspace; the path is the join (no in-memory pairing) | `class FrameStore: def __init__(self, directory: Path, keep: int = 20, max_age_s: int = 3600); def path_for(self, turn_id: str) -> Path; def exists(self, turn_id: str) -> bool; async def put(self, turn_id: str, data: bytes) -> Literal["created", "same", "conflict"]` (sha256 compare; temp + `os.replace`, 0600, dir 0700; in a thread); `async def sweep(self) -> int` |
| `core/opchain.py` | serialised agentd op issuing | `class OpChain: def start(self) -> None; def submit(self, factory: Callable[[], Awaitable[T]]) -> asyncio.Future[T]; async def aclose(self) -> None` |
| `core/pipeline.py` | **the orchestrator**: the only place that knows the step order. Phone messages → agentd ops; agentd events → phone messages; per-turn segmenter, chunk index, narration rate rule (§4.4), soft/turn timers (paused while confirming), supersede, busy handling, cancel sequence, answer mapping, backend gating, E_INTERRUPTED on boot change, frame grace log | `class Pipeline: def __init__(self, *, turns: TurnRegistry, frames: FrameStore, agent: AgentPort, clients: ClientSink, ops: OpChain, clock: Clock, cfg: PipelineConfig, log: logging.Logger)`; `def on_ask(self, msg: Ask, device_id: str) -> None`; `def on_cancel(self, turn_id: str, device_id: str) -> None`; `def on_answer(self, msg: Answer, device_id: str) -> None`; `def on_reset(self, msg: Reset, device_id: str) -> None`; `def on_agent_event(self, ev: AgentEvent) -> None`; `def on_backend(self, info: BackendInfo) -> None` (broadcasts `backend_state`); `def on_agent_resumed(self, boot_changed: bool, interrupted_uids: list[str]) -> None`; `def resend_terminal(self, turn_id: str, device_id: str) -> bool`; `def snapshot(self) -> dict[str, object]`; `async def aclose(self) -> None`; `@dataclass(frozen=True) class PipelineConfig: soft_timeout_s=15.0; turn_timeout_s=300.0; backend_wait_s=2.0; frame_grace_s=5.0; confirm_window_s=10.0; asks_per_min=30; narration_quiet_s=3.0; narration_min_gap_s=6.0` |

`on_ask` in order, without awaiting: classify duplicate (→ `ack{duplicate}` + `resend_terminal`) → rate limit → backend state (`ONLINE` → go; `CONNECTING` → schedule a ≤ 2 s `wait_online`; other → turn error per PROTOCOL §4.9) → `ack` → mark active (an older active turn gets `E_CANCELLED "superseded"` and an `interrupt` on the chain) → `ops.submit(ask)` with `build_ask_text(text, frames.path_for(T) if has_frame else None)` and `attachments` only if `frames.exists(T)`. Ask result: `turn_uid` → `status started`, start timers; `busy` → own turn active ? interrupt + retry once : `E_BACKEND_BUSY`; `paused` → `E_PAUSED`; anything else → `E_INTERNAL`.

### 5.4 `agent/` (agentd client, written from the documented API)
| Path | Responsibility | Public API |
|---|---|---|
| `agent/protocol.py` | agentd constants, op builders and event decoding into `core.ports` types; unknown events → `None` | `API_VERSION = "1.3"`, `CONV = "voice:local"`, `MAX_LINE_BYTES = 1 << 20`, `CLOSING_CODES`; `def op_hello(token, client, epoch) -> dict`, `op_subscribe(after: tuple[str, int] \| None)`, `op_status()`, `op_ask(turn, text, attachments)`, `op_interrupt(turn)`, `op_confirm(question_id, approved)`, `op_revoke_all()`, `op_steer(turn, text)`, `op_reset(hard)`, `op_warm()`; `def decode_event(obj: dict) -> AgentEvent \| None` |
| `agent/link.py` | one NDJSON connection: id-matched futures, ordered writes under a lock, reader task dispatching events in order, all pending calls fail with `AgentClosed` on EOF, lines > 1 MiB rejected | `class AgentLink: @classmethod async def open(cls, path: Path, on_event: Callable[[dict], None]) -> AgentLink; async def call(self, op: dict, timeout_s: float = 10.0) -> dict` (returns `data`; raises `AgentCallError` on `ok:false`, `AgentClosed` on EOF, `TimeoutError`); `async def wait_closed(self) -> None; async def close(self) -> None`; `class AgentClosed(Exception)` |
| `agent/token.py` | voice-token discovery, re-read at every connect | `def read_voice_token(mac_home: Path, override: Path \| None) -> str \| None` (`override` → `run/voice-token` → `run/dev-tokens.json["voice"]`; requires ≥ 32 chars; never logs the value) |
| `agent/session.py` | implements `AgentPort`. Supervisor loop: token → `AgentLink.open` → `hello` (pinned API, per-process epoch, `conversations:["voice:local"]`) → first-run `warm` + `reset` (flag in `~/.glasses/state.json`) → `subscribe` (with `after` when the boot is unchanged; `gap` → fresh) → `status`. Maps failures to `BackendInfo` (PROTOCOL §9.7) and backs off 0.2…10 s (`version_mismatch`: 60 s). Drops events with `(boot, seq)` ≤ last applied. Calls `on_resumed(boot_changed, hello.interrupted)` after a reconnect | `class AgentSession(AgentPort): def __init__(self, *, socket_path: Path, mac_home: Path, token_file: Path \| None, state_file: Path, api: str, client_name: str, on_event: Callable[[AgentEvent], None], on_state: Callable[[BackendInfo], None], on_resumed: Callable[[bool, list[str]], None], log: logging.Logger)`; `def start(self) -> None`; `async def stop(self) -> None`; plus every `AgentPort` member |

### 5.5 `auth/`
| Path | Responsibility | Public API |
|---|---|---|
| `auth/token.py` | `~/.glasses/token`: 32 random bytes base64url (43 chars), created atomically 0600 in a 0700 dir; refuses group/world-readable files; mtime-poll watcher | `def generate_token() -> str`; `def load_or_create_token(path: Path, override: str \| None = None) -> str`; `def rotate_token(path: Path) -> str`; `def watch_token(path: Path, on_change: Callable[[str], None], interval_s: float = 1.0) -> asyncio.Task[None]` (on change `app.py` swaps the guard token and calls `hub.close_all(4401, "token rotated")`) |
| `auth/verify.py` | strict bearer parsing, constant-time compare of SHA-256 digests | `def extract_bearer(header: str \| None) -> str \| None`; `def verify_token(presented: str \| None, expected: str) -> bool` |
| `auth/guard.py` | aiohttp middleware: `/health` open; `Origin` → 403; per-IP lockout (10 failures / 60 s → 429 for 60 s); bearer → 401 | `class AuthGuard: def __init__(self, token: str, clock: Clock); def set_token(self, token: str) -> None; def sweep(self) -> None; @web.middleware async def middleware(self, request, handler)` |
| `auth/pairing.py` | LAN addresses (parse `ifconfig`, `en0` first, IPv4, non-internal) and pairing URI | `def lan_addresses() -> list[str]`; `def build_pairing_uri(hosts: list[str], port: int, token: str, name: str) -> str` |
| `auth/pair_cli.py` | `glasses-adapter pair [--rotate] [--uri-only]`; prints hosts, port, token, URI (stdout is fine here) | `def pair_main(args: argparse.Namespace, cfg: Config) -> int` |

### 5.6 `http/` and `ws/`
| Path | Responsibility | Public API |
|---|---|---|
| `http/server.py` | builds the aiohttp `Application` (`client_max_size` 4 MiB backstop), routes, JSON 404/500 middleware, starts `AppRunner` + `TCPSite`; on `EADDRINUSE` logs a hint (`lsof -iTCP:7717`) and raises (exit code 2); logs `{"msg":"http.listening","port":N}` | `def build_app(*, guard: AuthGuard, hub: Hub, frames: FrameStore, status: Callable[[], dict]) -> web.Application`; `async def start_http(app: web.Application, host: str, port: int) -> tuple[web.AppRunner, int]` |
| `http/health.py` | `GET /health` | `async def handle_health(request) -> web.Response` |
| `http/frames.py` | `PUT /v1/frames/{turn_id}`: id → `Content-Type` → per-IP rate (60/min) → `Content-Length` (missing 411, > 2 MiB 413) **before reading**, then actual length + `FF D8 FF`, then `FrameStore.put` → 201/200/409 | `def make_frames_handler(frames: FrameStore, clock: Clock) -> Handler` |
| `http/status.py` | `GET /v1/status` debug snapshot (devices, backend, open turns, frames dir usage, recent logs); no tokens | `def make_status_handler(snapshot: Callable[[], dict]) -> Handler` |
| `http/respond.py` | `def json_ok(status: int, body: dict) -> web.Response`; `def json_error(status: int, code: str, message: str) -> web.Response` | |
| `ws/hub.py` | `GET /v1/ws` handler: device map (max 4, supersede → 4409), per-device `ReplayLog`, `seq` assignment, `send_to`/`broadcast` (non-blocking), `close_all`; implements `ClientSink` | `class Hub(ClientSink): def __init__(self, *, session_id: str, pipeline_ref: Callable[[], Pipeline], backend: Callable[[], BackendInfo], limits: dict, log); async def handle(self, request: web.Request) -> web.WebSocketResponse; def send_to(self, device_id, payload) -> None; def broadcast(self, payload) -> None; async def close_all(self, code: int, reason: str) -> None; def snapshot(self) -> dict` |
| `ws/connection.py` | per socket: 5 s hello timer (4408), first-message check (4400, 4426), bounded queue + writer task (overflow → 1013), binary → 1003, > 64 KiB → 1009, per-device ask rate counter | `class DeviceConnection: def __init__(self, ws: web.WebSocketResponse, log); device_id: str \| None; def enqueue(self, msg: dict) -> bool; async def close(self, code: int, reason: str) -> None; def start_writer(self) -> None` |
| `ws/handlers.py` | `hello` → `welcome` + replay (or `reset`); `ask`/`cancel`/`answer`/`reset` → pipeline; `ping` → `pong`; parse errors → `error` | `async def dispatch(conn: DeviceConnection, text: str, hub: Hub, pipeline: Pipeline) -> None` |
| `ws/replay.py` | per-device ring (500 messages / 10 min) | `class ReplayLog: def __init__(self, max_items: int = 500, max_age_s: float = 600); def append(self, payload: dict, now: float) -> dict` (adds `seq`); `def since(self, last_seq: int, now: float) -> list[dict] \| None` (`None` = gap) |

### 5.7 `storage/` and `devtools/`
| Path | Responsibility | Public API |
|---|---|---|
| `storage/sweeper.py` | every 5 min, never overlapping: `frames.sweep()`, `turns.sweep()`, `guard.sweep()` | `def start_sweeper(*, frames, turns, guard, clock, interval_s: float = 300) -> asyncio.Task[None]` |
| `devtools/fake_agentd.py` | **fake agentd** on a unix socket implementing the subset Glasses uses (hello with token/api/epoch checks, subscribe with `after` replay and `gap`, status, ask with `busy`, interrupt, confirm with `stale_question`, revoke_all, steer, reset, warm) and emitting events with `boot`/`seq`. Tests script it; `--script demo` streams "I heard: <text>. Photo: yes/no." word by word, emits a `tool_start` narration, and raises a `confirm` when the text contains "send" | `class FakeAgentd: def __init__(self, socket_path: Path, token: str, api: str = "1.3"); async def start(self) -> None; async def stop(self) -> None; async def restart(self, new_boot: bool = True) -> None; on_ask: Callable[[dict], Awaitable[None]] \| None; async def emit(self, ev: dict) -> None` (fills conv/boot/seq/turn_uid); `received: list[dict]` (every op, for assertions); `def set_close_mode(self, code: str) -> None` (next hello answers `unauthorized`/`version_mismatch`); `async def serve_fake(socket_path: Path, token_file: Path, script: str) -> None` |

### 5.8 Tests (`adapter/tests/`, mirrors `src/`)
pytest + pytest-asyncio; **adapter tests talk to `FakeAgentd` over a real unix socket** in `tmp_path` (short path: use `tempfile.mkdtemp(dir="/tmp")`-style dirs because macOS limits unix socket paths to 104 bytes).
- `conftest.py`: fixtures `mac_home` (tmp `run/`, `workspace/`), `fake_agentd` (started, voice token written to `run/voice-token`), `adapter` (`start_adapter` with port 0 and short timeouts), `phone` (aiohttp `ClientSession.ws_connect` with bearer + `hello`), `schemas` (loads `../protocol/schemas` into a `referencing.Registry`).
- `test_config.py`, `test_log.py` (redaction of tokens/64-hex; nothing on stdout).
- `core/test_wire.py`: every schema example parses/validates; every builder's output validates; classification-order fixtures.
- `core/test_speech.py`: first sentence released immediately; decimals/abbreviations; merge of short sentences; 240-char cut; markdown/code/URL stripping; flush.
- `core/test_confirm.py`: table of utterances → yes/no/change/stop.
- `core/test_prompt.py`: snapshot of both notes.
- `core/test_turns.py`, `core/test_frames.py` (atomic write, same/conflict, sweep keeps newest 20), `core/test_opchain.py` (order, exception isolation).
- `core/test_pipeline.py` (fake `AgentPort` + fake `ClientSink`): ack in the same call as `on_ask`; ask text contains the frame path and attachments only when the file exists; `speak` index/order and `tool_follows` buffer clear; `say` flushes first; narration rate rule; confirm → `confirm` with `expires_in_ms`, timers paused; answer yes/no/change/stop → exact op sequences; stale → `confirm_closed expired`; cancel with and without open confirm (order `confirm false → revoke_all → interrupt`); supersede; busy own vs foreign; error kinds → codes; soft timeout once; turn timeout → interrupt + `E_TIMEOUT`; backend offline/auth/incompatible rejections; `CONNECTING` waits ≤ 2 s; boot change → `E_INTERRUPTED`; a throwing handler fails only its turn.
- `agent/test_protocol.py` (decode every event type, unknown → None), `agent/test_link.py` (ids, response order, EOF fails pending, > 1 MiB rejected), `agent/test_token.py`, `agent/test_session.py` (hello fields and pinned api; epoch reused across reconnect; token re-read after `unauthorized`; `version_mismatch` → INCOMPATIBLE; missing socket → OFFLINE; resume with `after`; `gap` → fresh subscribe; warm+reset exactly once across restarts).
- `auth/test_token.py` (perms, rotate, watcher fires once), `auth/test_verify.py`, `auth/test_guard.py`, `auth/test_pairing.py` (URI validates against `pairing.schema.json`).
- `ws/test_replay.py`, `ws/test_connection.py` (4408, 4400, 4426, 1003, 1009, 1013, 4409).
- `http/test_routes.py`: 401 on every route except `/health`; `Origin` → 403; lockout 429; 411/413 decided before the body; JPEG magic; 201/200/409; health body validates.
- `integration/test_end_to_end.py`: adapter + FakeAgentd + fake phone: hello → welcome(backend online); PUT frame; ask → ack → status started → speak chunks → reply; resume replay after a phone disconnect mid-turn; confirm round trip ("yes" → agentd `confirm approved`); cancel during confirm (exact op order at the fake); FakeAgentd stopped → `backend_state offline` + ask `E_BACKEND_OFFLINE`; FakeAgentd restarted with a new boot mid-turn → `E_INTERRUPTED`; token rotation closes 4401.
- `integration/test_cli.py`: spawn `python -m glasses_adapter serve` with `GLASSES_PORT=0` → stderr has `http.listening`, stdout empty; SIGTERM → exit 0 within 3 s.

Done when: `cd adapter && uv sync && uv run ruff check && uv run mypy && uv run pytest` passes.

### 5.9 Environment (read only in `config.py`)
| Variable | Default |
|---|---|
| `GLASSES_HOST` | `0.0.0.0` |
| `GLASSES_PORT` | `7717` (`0` in tests) |
| `GLASSES_HOME` | `~/.glasses` (`token`, `state.json`) |
| `GLASSES_TOKEN` | tests only |
| `MAC_HOME` | `~/.mac-agent` (same variable OpenValet uses) |
| `GLASSES_AGENT_SOCKET` | `$MAC_HOME/run/agent.sock` |
| `GLASSES_AGENT_TOKEN_FILE` | unset (→ `voice-token`, then `dev-tokens.json`) |
| `GLASSES_AGENT_API` | `1.3` |
| `GLASSES_FRAMES_DIR` | `$MAC_HOME/workspace/glasses/frames` |
| `GLASSES_FRESH_SESSION` | `1` (first-run warm+reset) |
| `GLASSES_SOFT_TIMEOUT_MS` | `15000` |
| `GLASSES_TURN_TIMEOUT_MS` | `300000` |
| `GLASSES_LOG_LEVEL` | `info` |

---

## 6. Android (WP2 + WP3): every file

Root `android/`. Package and applicationId `dev.openvalet.glasses`. AGP 8.11.1, Kotlin 2.2.21, Gradle 8.14.3 wrapper, JDK 17, compile/target 35, min 29, ABI `arm64-v8a` only. Manifest meta-data `com.meta.wearable.mwdat.APPLICATION_ID=0`, `CLIENT_TOKEN=0`, `ANALYTICS_OPT_OUT=true`. Cleartext allowed via `network_security_config` (LAN IP).

### 6.1 Gradle (WP2)
| Path | Content |
|---|---|
| `settings.gradle.kts` | `pluginManagement`/`dependencyResolutionManagement` with `google()`, `mavenCentral()`; `rootProject.name = "glasses"`; `include(":app")` |
| `build.gradle.kts` | plugin aliases with `apply false` |
| `gradle.properties` | `org.gradle.jvmargs=-Xmx3g`, `android.useAndroidX=true`, `kotlin.code.style=official`, `org.gradle.caching=true`, `org.gradle.configuration-cache=true` |
| `gradle/libs.versions.toml` | **all** versions (below) |
| `gradle/wrapper/gradle-wrapper.properties`, `gradle-wrapper.jar`, `gradlew`, `gradlew.bat` | Gradle **8.14.3**. Generate in an **empty temp dir** with brew Gradle (`gradle wrapper --gradle-version 8.14.3 --distribution-type bin`) and copy in; never let Gradle 9 configure this AGP 8 project |
| `app/build.gradle.kts` | namespace/applicationId `dev.openvalet.glasses`; versionName `0.1.0`; `ndk { abiFilters += "arm64-v8a" }`; `buildFeatures { compose = true; buildConfig = true }`; `kotlin { jvmToolchain(17) }`; `testOptions.unitTests.isReturnDefaultValues = true`; `sourceSets["test"].resources.srcDir("../../protocol/schemas")` |
| `app/proguard-rules.pro` | empty |

`libs.versions.toml`:
| Group | Versions |
|---|---|
| Build | agp 8.11.1, kotlin 2.2.21 |
| Kotlin | coroutines 1.11.0, serialization-json 1.9.0 |
| AndroidX | composeBom 2025.08.00 (ui, material3, ui-tooling-preview; ui-tooling debug), activityCompose 1.10.1, coreKtx 1.16.0, lifecycle 2.9.4 (runtime-ktx, service, viewmodel-compose, runtime-compose), datastore-preferences 1.1.7, androidx.media 1.7.0, camerax 1.4.2 (core, camera2, lifecycle) |
| Network & SDK | okhttp 4.12.0, mwdat 1.1.0 (`mwdat-core`, `mwdat-camera`) |
| Tests | junit 4.13.2, kotlinx-coroutines-test 1.11.0, turbine 1.2.1, okhttp-mockwebserver 4.12.0 (all `testImplementation`) |

Plugins: android-application, kotlin-android, kotlin-compose, kotlin-serialization. **Do not** use activity-compose 1.11+ or core 1.17+ (they need compileSdk 36).

### 6.2 Manifest and resources (WP2)
- Permissions: INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_NETWORK_STATE, WAKE_LOCK, RECORD_AUDIO, MODIFY_AUDIO_SETTINGS, BLUETOOTH (maxSdkVersion 30), BLUETOOTH_CONNECT, CAMERA, POST_NOTIFICATIONS, FOREGROUND_SERVICE, FOREGROUND_SERVICE_CONNECTED_DEVICE, FOREGROUND_SERVICE_MICROPHONE, FOREGROUND_SERVICE_CAMERA, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS. `uses-feature android.hardware.camera required=false`.
- `<queries>`: `android.speech.RecognitionService`, `android.intent.action.TTS_SERVICE`.
- `application android:name=".GlassesApp"`, `allowBackup=false`, `networkSecurityConfig`, the three mwdat meta-data entries.
- `MainActivity`: exported, `singleTask`; LAUNCHER filter; VIEW/BROWSABLE filter for scheme `glasses` used **only** for the DAT registration callback; separate non-BROWSABLE filter for action `dev.openvalet.glasses.PAIR` (DEFAULT category).
- `service .service.GlassesSessionService`: `foregroundServiceType="connectedDevice|microphone|camera"`, not exported. No `MediaButtonReceiver`.
- Resources: `res/xml/network_security_config.xml`, `res/values/strings.xml`, `res/values/themes.xml`, `res/drawable/ic_notification.xml`, adaptive vector launcher icon.

### 6.3 Root package `dev.openvalet.glasses` (WP2)
| File | Responsibility |
|---|---|
| `GlassesApp.kt` | `class GlassesApp : Application()`; `lateinit var graph: AppGraph` built in `onCreate` (constructors do no I/O). |
| `AppGraph.kt` | manual DI, the only place concrete classes meet (wiring in §11.5). Holds `applicationScope`, `AndroidLogger` (never logs the token), `SystemClock`-based `Clock`. |
| `MainActivity.kt` | hosts `GlassesRoot`; registers launchers (runtime permissions, `glasses.registration.permissionContract()`, battery intent); routes intents: DAT callback → `glasses.registration.handleIntent`, `dev.openvalet.glasses.PAIR` → `PairIntentRouter` → Pair screen in confirm mode; starts/stops the service through `SessionServiceController`. |

### 6.4 `core/` (WP2): pure Kotlin
No imports from `android.*`, `androidx.*`, `com.meta.*`, `okhttp3.*`.

| File | Responsibility / API |
|---|---|
| `Ports.kt` | **contract, verbatim in §11.5** |
| `Infra.kt` | `Logger`, `Clock`, `DispatcherProvider`, `DefaultDispatchers` (§11.5) |
| `SessionState.kt` | `data class SessionState(val phase: Phase = Phase.Off, val link: LinkStatus = LinkStatus.Unpaired, val glasses: GlassesStatus = GlassesStatus.NotRegistered, val frameSource: FrameSourceKind? = null, val partial: String = "", val spokenText: String = "", val statusLine: String? = null, val lastTurn: TurnSummary? = null)`; `sealed interface Phase { data object Off; data object Idle; data object Ready; data class Listening(val turnId: String); data class Answering(val turnId: String, val transcript: String, val replied: Boolean = false); data class Confirming(val turnId: String, val transcript: String, val questionId: String, val prompt: String) }`; `data class TurnSummary(val turnId: String, val question: String, val answer: String, val outcome: String)` |
| `SessionEvent.kt` | `sealed interface SessionEvent`: `Start`, `Stop`, `Triggered(trigger)`, `RouteReady(turnId, kind: InputRouteKind)`, `SttPartial(turnId, text)`, `SttFinal(turnId, text, confidence: Float?)`, `SttFailed(turnId, kind: SttErrorKind)`, `FrameCaptured(turnId, source: FrameSourceKind?)`, `AskFailed(turnId, reason: String)`, `Adapter(event: AdapterEvent)`, `SpeechDrained(turnId)`, `ConfirmHeard(turnId, questionId, text)`, `ConfirmSilent(turnId, questionId)`, `AnswerTapped(approved: Boolean)`, `ReplyTimeout(turnId)`, `LinkChanged(link: LinkStatus)`, `GlassesChanged(status: GlassesStatus)`, `ResetRequested(hard: Boolean)` |
| `SessionEffect.kt` | `sealed interface SessionEffect`: `BeginTurn(turnId)`, `FinishListening(turnId)`, `SendAsk(turnId, text, confidence: Float?)`, `EnqueueSpeech(turnId, index: Int, text)`, `ExpectChunks(turnId, chunks: Int, fallbackText: String)`, `ListenForConfirm(turnId, questionId, prompt, listenMs: Long)`, `StopConfirmListening(turnId)`, `SendAnswer(turnId, questionId, text: String?, approved: Boolean?)`, `Speak(text)` (system line, appended to the current queue or spoken alone), `Earcon(kind: Earcon)`, `CancelTurn(turnId, notifyAdapter: Boolean)`, `StartReplyTimer(turnId, ms: Long)`, `SendReset(hard: Boolean)` |
| `Reducer.kt` | `data class Transition(val state: SessionState, val effects: List<SessionEffect>)`; `fun reduce(s: SessionState, e: SessionEvent, cfg: SessionConfig, newTurnId: () -> String): Transition` — pure and total; table §6.4.1; events for another `turnId` ignored |
| `Wording.kt` | pure phrase table: `object Wording { fun forError(code: String, agentKind: String?): String?` (PROTOCOL §6.1; `null` → earcon only); constants `CANT_REACH_MAC`, `STILL_WORKING`, `NO_ANSWER`, `LOST_CONNECTION`, `WONT_DO_IT`, `CONFIRM_EXPIRED`, `STARTING_FRESH` `}` |
| `SpeechQueue.kt` | pure ordered queue: `class SpeechQueue { fun add(index: Int, text: String); fun addSystem(text: String); fun next(): SpeechItem?; fun requeueHead(item: SpeechItem); var paused: Boolean; fun spokenThrough(): Int; fun clear() }`; `data class SpeechItem(val index: Int?, val text: String)` (out-of-order indexes wait for the gap; a gap older than 2 s is skipped) |
| `SessionOrchestrator.kt` | the actor: `class SessionOrchestrator(deps: SessionDeps, settings: StateFlow<GlassesSettings>, dispatchers: DispatcherProvider, clock: Clock, log: Logger)` with `val state: StateFlow<SessionState>`, `fun start(scope: CoroutineScope)`, `fun send(e: SessionEvent)`, `fun stop()`; `start` collects `adapter.events`, `adapter.link`, `glasses.status` and every `TriggerSource` into `send` |
| `TurnRunner.kt` | runs effects in `turnScope` (§3.2); owns the per-turn `SpeechQueue` + speaker coroutine and the confirm listen job; calls `adapter.consumed(turnId)` after a terminal event is reduced; the only class that calls ports |
| `TurnTimeline.kt` | per-turn monotonic marks (pressed, routeReady, frameCaptured, frameUploaded, sttFinal, askSent, acked, started, firstSpeak, firstAudible, confirm, reply, drained) for Diagnostics |
| `SessionConfig.kt` | `data class SessionConfig(val sttMaxMs: Long = 30_000, val replyTimeoutMs: Long = 305_000, val confirmMarginMs: Long = 1_500, val language: String = "en-US", val speakNarration: Boolean = true) { companion object { fun from(s: GlassesSettings, link: LinkStatus): SessionConfig } }` (`replyTimeoutMs = turnTimeoutMs + 5 s` from `LinkStatus.Connected`) |
| `Backoff.kt` | pure: 0.5, 1, 2, 4, 8, 15, 30 s cap, ±20 % jitter, `reset()` |

#### 6.4.1 Reducer table (each row is a unit test)
| Phase | Event | → Phase | Effects |
|---|---|---|---|
| Off | Start | Ready if link Connected, else Idle | — |
| Idle/Ready | trigger PRESS or TOGGLE | Listening(new T) | `BeginTurn(T)` |
| Listening | RouteReady | Listening | `Earcon(LISTEN)` |
| Listening | trigger RELEASE or TOGGLE | Listening | `FinishListening(T)` |
| Listening | SttFinal("") or SttFailed | Ready | `CancelTurn(T,false)`, `Earcon(ERROR)` |
| Listening | SttFinal(text) | Answering(T, text) | `SendAsk`, `StartReplyTimer(T, replyTimeoutMs)` |
| Listening | trigger INTERRUPT | Ready | `CancelTurn(T,false)` |
| Answering | AskFailed | Ready | `CancelTurn(T,false)`, `Speak(CANT_REACH_MAC)` |
| Answering/Confirming | Adapter Speak(T) | same | `EnqueueSpeech(T, index, text)` (narration only if `speakNarration`) |
| Answering | Adapter Status(T, SLOW) | Answering | `Speak(STILL_WORKING)` |
| Answering | Adapter Status(T, other) | Answering | — (statusLine updated) |
| Answering | Adapter Confirm(T) | Confirming(T, q, prompt) | `ListenForConfirm(T, q, prompt, max(0, expiresInMs − confirmMarginMs))` |
| Confirming | ConfirmHeard(T, q, text) | Answering | `SendAnswer(T, q, text, null)` |
| Confirming | ConfirmSilent(T, q) | Answering | `SendAnswer(T, q, null, false)`, `Speak(WONT_DO_IT)` |
| Confirming | AnswerTapped(a) | Answering | `StopConfirmListening(T)`, `SendAnswer(T, q, null, a)` |
| Confirming | trigger PRESS or TOGGLE | Confirming | `ListenForConfirm(T, q, "", remaining)` (listen again, no prompt) |
| Confirming | Adapter ConfirmClosed(T, q) | Answering | `StopConfirmListening(T)`; `Speak(CONFIRM_EXPIRED)` if outcome `expired` |
| Answering | Adapter ConfirmClosed(T, outcome expired) | Answering | `Speak(CONFIRM_EXPIRED)` |
| Answering/Confirming | Adapter Reply(T) | Answering(replied=true) | `StopConfirmListening(T)` if confirming, `ExpectChunks(T, chunks, text)`, `Earcon(ERROR)` if interrupted |
| Answering(replied) | SpeechDrained(T) | Ready | — (lastTurn set) |
| Answering/Confirming | Adapter Failed(T, code) | Ready | `CancelTurn(T,false)`, `Speak(Wording.forError)` or `Earcon(ERROR)` |
| Answering/Confirming | ReplyTimeout(T) | Ready | `CancelTurn(T,true)`, `Speak(NO_ANSWER)` |
| Answering/Confirming | trigger INTERRUPT | Ready | `CancelTurn(T,true)`, `Earcon(SENT)` |
| Answering | trigger PRESS or TOGGLE | Listening(new) | `CancelTurn(old,true)`, `BeginTurn(new)` (barge-in) |
| Listening (route GLASSES_SCO) | GlassesChanged(not Ready) | Listening | — (STT continues on the phone mic after SCO drops; an STT error ends the turn) |
| any | Adapter event for a non-current turn | same | ignored |
| any | LinkChanged | Idle↔Ready when no turn is open | `Speak(LOST_CONNECTION)` on Connected→Disconnected, at most once per 60 s |
| Idle/Ready | ResetRequested(hard) | same | `SendReset(hard)`, `Speak(STARTING_FRESH)` |
| any | Stop | Off | `CancelTurn(current, true)` |

### 6.5 `net/` (WP2)
| File | Responsibility / API |
|---|---|
| `ProtocolModels.kt` | `@Serializable` mirrors of every WS schema + `PairingInfo` + HTTP bodies. `Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }`. Decoding reads `type` from a `JsonObject` first and skips unknown types; enum-like fields (`status.state`, `backend.state`, `speak.source`, `outcome`, `error.code`, `agent_kind`) are `String`s mapped in code, so new values never throw. `fun decodeServer(text: String): ServerMessage?`, `fun encodeClient(msg: ClientMessage): String` |
| `HttpClients.kt` | `class HttpClients(tokenProvider: () -> String?)`: `val base: OkHttpClient` (auth interceptor, connect 3 s, call 15 s, no `Origin`), `val ws` (pingInterval 15 s, readTimeout 0). Never logs `Authorization` |
| `AdapterClient.kt` | `class AdapterClient(http: HttpClients, settings: SettingsRepository, tokens: TokenStore, network: NetworkMonitor, dispatchers: DispatcherProvider, clock: Clock, log: Logger) : AdapterGateway`. Supervisor coroutine: connect → `hello` (resume) → `welcome` → replay → backoff; wakes on network edge or `connectNow()`. Tracks `lastSeq`/`sessionId`; keeps unfinished asks (3 s ack resend once per connection, resend on `resume: reset`; a turn-scoped error satisfies the ack wait); keeps each turn's exact JPEG (current + one older) until terminal or cancel and re-PUTs identical bytes after reset or a failed PUT; drops duplicate terminal messages; `events` = `MutableSharedFlow(replay = 0, extraBufferCapacity = 256)` (speak chunks are many), terminal events re-emitted on `start` until `consumed`; maps close codes to `DisconnectReason`; two 401s → `Disconnected(AUTH)` and stop |
| `AdapterHttp.kt` | `suspend fun putFrame(client: OkHttpClient, baseUrl: String, turnId: String, jpeg: ByteArray)` via `Call.await()` (cancellable); `suspend fun health(client, host, port, timeoutMs): HealthInfo?` |
| `HostProber.kt` | `suspend fun pickHost(hosts: List<String>, port: Int, probe: suspend (String) -> Boolean): String?` — all in parallel, first success wins, 1 s each |
| `NetworkMonitor.kt` | `class NetworkMonitor(context: Context) { val available: StateFlow<Boolean> }` via `registerDefaultNetworkCallback` |

### 6.6 `settings/` (WP2)
| File | Responsibility / API |
|---|---|
| `GlassesSettings.kt` | data class + enums, **verbatim in §11.5** |
| `SettingsRepository.kt` | DataStore `glasses_settings`: `val settings: StateFlow<GlassesSettings>`, `suspend fun update(f: (GlassesSettings) -> GlassesSettings)`, `suspend fun deviceId(): String` |
| `SettingsMapper.kt` | pure Preferences ↔ `GlassesSettings` (map-based, testable without Android) |
| `TokenStore.kt` | AndroidKeyStore AES-256-GCM key `glasses_token_key`; IV + ciphertext in DataStore; `suspend fun save(token)`, `suspend fun load(): String?`, `fun current(): String?`, `suspend fun clear()`; never logged |
| `PairingUri.kt` | pure `fun parse(uri: String): PairingInfo?`, `fun build(info: PairingInfo): String` per `pairing.schema.json` |
| `PairIntentRouter.kt` | pure `fun route(action: String?, scheme: String?, categories: Set<String>, pairExtra: String?): PairRoute`; `sealed interface PairRoute { data class Confirm(val info: PairingInfo); data object Reject; data object NotPairing }` |

### 6.7 `service/` (WP2)
| File | Responsibility |
|---|---|
| `GlassesSessionService.kt` | `LifecycleService`. `onCreate`: `startForeground` with `FgsTypes.fgsTypesFor(granted, phoneCamera)` in try/catch (failure → notification + `stopSelf()`); `WifiLock(FULL_LOW_LATENCY)`; `graph.audio.start()`, `graph.glasses.link.start(lifecycleScope)`, `graph.adapter.start(lifecycleScope)`, `graph.orchestrator.start(lifecycleScope)`; partial wake lock only while a turn is open (3 min cap); notification actions Talk / Stop talking / Stop. `onDestroy`: reverse order, release locks |
| `FgsTypes.kt` | pure `fun fgsTypesFor(granted: Set<String>, phoneCamera: Boolean): Int`, `fun canStart(granted: Set<String>): Boolean` |
| `NotificationTriggerSource.kt` | `class NotificationTriggerSource : TriggerSource { fun emit(kind: TriggerKind) }` (`MutableSharedFlow(extraBufferCapacity = 8)`) |
| `SessionServiceController.kt` | `fun start(ctx: Context): StartResult` (`Started` / `MissingPermissions(list)`), `fun stop(ctx: Context)`, `val isRunning: StateFlow<Boolean>` |
| `SessionNotification.kt` | channel `glasses_session` (LOW), builder, action intents |
| `BatteryOptimization.kt` | `isIgnoring(ctx)`, `requestIntent(ctx)`, `samsungSleepingAppsIntent(ctx)` |

### 6.8 `ui/` (WP2)
| File | Responsibility |
|---|---|
| `GlassesRoot.kt` | theme + `Screen` state (Onboarding, Home, Pair, Settings, Diagnostics) |
| `MainViewModel.kt` | combines `orchestrator.state`, settings, `glasses.link.status`, `adapter.link`, service running, `glasses.diagnostics`, `audio.diagnostics` into `UiState`. Intents: `talkDown/Up`, `interrupt`, `answer(approved)`, `start/stopSession`, `savePairing`, `testConnection`, `newConversation` |
| `OnboardingScreen.kt` | checklist: runtime permissions; Meta AI app with Developer Mode; register with DAT; glasses CAMERA permission; pair with the Mac; battery exemption |
| `HomeScreen.kt` | chips (adapter link, **OpenValet state** from `backend`, glasses, frame source); big Talk button (hold = push-to-talk, tap = toggle, tap while busy = interrupt); live partial transcript; streamed answer text (`spokenText`); during Confirming a card with the prompt and **Yes / No** buttons; last Q/A; last-frame thumbnail; Start/Stop |
| `PairScreen.kt` | manual host/port/token (masked) + Test (health, then authed hello); confirm mode for the PAIR intent |
| `ScreenTriggerSource.kt` | `class ScreenTriggerSource : TriggerSource { fun emit(kind: TriggerKind) }` |
| `SettingsScreen.kt` | every `GlassesSettings` field; "Start a new conversation" (`ResetRequested(false)`); unregister from Meta AI |
| `DiagnosticsScreen.kt` | turn timelines, glasses diagnostics (YUV layout + colour-check preview, override), audio diagnostics |
| `components/StatusChip.kt`, `TalkButton.kt`, `TurnCard.kt`, `ChecklistRow.kt`, `ConfirmCard.kt` | |

### 6.9 `glasses/` (WP3)
| File | Responsibility |
|---|---|
| `GlassesModule.kt` | entry point (§11.5). Constructor only builds objects; launches `Wearables.initialize(context)` on `appScope` with `dispatchers.default` (`status` = Connecting, `SdkUnavailable` on failure) |
| `WearablesGateway.kt` | thin wrapper over the DAT `Wearables` object (the only file that touches it directly besides camera classes) |
| `DatRegistration.kt` | implements `GlassesRegistration` (§11.5): `startRegistration`, `startUnregistration`, `handleIntent`, `checkPermissionStatus`, `RequestPermissionContract` |
| `GlassesSessionManager.kt` | implements `GlassesLink`: wait for REGISTERED + a device → `createSession(AutoDeviceSelector())` → `start()`; on STARTED attach the camera once; on STOPPED back off and recreate; exposes `camera: StateFlow<GlassesCameraStream?>` |
| `GlassesCameraStream.kt` | `addCamera(StreamConfiguration(videoQuality, frameRate = settings.fps, compressVideo = false))`, `stream.start()`; collects `videoStream` on `Default.limitedParallelism(1)` into `LatestFrameBuffer.write`; `errorStream`: critical → re-add after 1 s; HINGE_CLOSED/THERMAL_HOT/BATTERY_LOW → `Paused`; `val state: StateFlow<StreamState>` |
| `LatestFrameBuffer.kt` | pure lock-free triple buffer: `write(src: ByteBuffer, w, h, ptsUs, layout)`, `acquireLatest(): FrameLease?` |
| `YuvLayout.kt` | pure: `detect(size, w, h, override): Detected`, `nv12ToNv21`, `i420ToNv21` |
| `FrameEncoder.kt` | `encodeNv21(lease, maxEdge, quality): EncodedFrame`, `encodeBitmap(...)`, on Default |
| `GlassesStreamFrameSource.kt` | `FrameSource` (GLASSES_STREAM); refuses frames older than 1.5 s |
| `GlassesPhotoFrameSource.kt` | `FrameSource` (GLASSES_PHOTO) via `capturePhoto()`; 4 s timeout, one retry on CaptureInProgress |
| `PhoneCameraFrameSource.kt` | `FrameSource` (PHONE_CAMERA) via CameraX `ImageCapture` (MINIMIZE_LATENCY, ~1280×720), own `LifecycleRegistry` STARTED only while selected, EXIF rotation applied |
| `DefaultFrameSourceSelector.kt` | `FrameSourceSelector`: by `frameMode`; AUTO = fresh stream frame → photo **only while the stream is STREAMING** → phone camera (if `phoneCameraFallback`) → `null` |
| `GlassesDiagnostics.kt` | data class (§11.5) |

### 6.10 `audio/` (WP3)
| File | Responsibility |
|---|---|
| `AudioModule.kt` | entry point (§11.5) |
| `BluetoothAudioRoute.kt` | `AudioRoute`: API 31+: save mode, `MODE_IN_COMMUNICATION`, `setCommunicationDevice(BT SCO device)` (wait ≤ 1.5 s for the listener), else PHONE_MIC; API 29–30: `startBluetoothSco`. `close()` clears the device and restores the mode. Reference-counted |
| `PhoneSpeechToText.kt` | `SpeechToText` over `SpeechRecognizer` (on-device only if `isOnDeviceRecognitionAvailable`); calls on `Dispatchers.Main.immediate`, results via `callbackFlow`; busy/client errors recreate + retry once; on-device-unavailable (11/12/13) switches to the network recognizer for the process and retries once; `maxMs` enforced with a timer that calls `stopListening()` |
| `SttErrorMapper.kt` | pure error-code → `SttErrorKind` / empty Final (NO_MATCH, SPEECH_TIMEOUT) / internal on-device-unavailable |
| `TtsSpeaker.kt` | `SpeechOutput` over Android `TextToSpeech`: init awaited via `CompletableDeferred`; `speak` uses `QUEUE_FLUSH` with a unique utterance id, suspends until `onDone`/`onError`, cancellation calls `stop()`; audio attributes USAGE_ASSISTANT/CONTENT_TYPE_SPEECH (routes to the glasses over A2DP/SCO); rate from settings; text > 3900 chars split at sentence ends |
| `Earcons.kt` | `ToneGenerator` tones for LISTEN / SENT / ERROR |
| `MediaButtonTriggerSource.kt` | `MediaSessionCompat("glasses")`, state PLAYING, `setMediaButtonReceiver(null)`; HEADSETHOOK, PLAY_PAUSE, PLAY, PAUSE → TOGGLE; NEXT → INTERRUPT; active between `start()` and `stop()` |
| `MediaKeyMapper.kt` | pure keycode → `TriggerKind?` |
| `AudioDiagnostics.kt` | data class (§11.5) |

### 6.11 Android tests (`app/src/test/java/dev/openvalet/glasses/…`)
JUnit4, kotlinx-coroutines-test, Turbine, MockWebServer. No Robolectric: Android-touching classes stay thin; logic lives in pure helpers.
- **WP2:** `core/ReducerTest` (every row of §6.4.1 + stale turn + barge-in), `core/SpeechQueueTest` (order, gaps, requeueHead, pause), `core/SessionOrchestratorTest` with fakes in `core/fakes/` (upload overlaps STT: ask at STT final + ε while upload is slow; Interrupt while upload suspended; `has_frame` from selector; speak chunks spoken in order while the answer streams; confirm: current chunk re-queued, prompt spoken, ConfirmHeard → answer sent, queue resumes; silence → `approved=false`; Reply with chunks=0 speaks text; reply timeout; AskFailed; settings change applies next turn), `core/WordingTest`, `core/BackoffTest`, `net/ProtocolModelsTest` (every example of every WS schema decodes and re-encodes; unknown type/state ignored), `net/AdapterClientTest` (MockWebServer: auth header + hello; resume replay; reset → resend asks + identical frame bytes; failed PUT retried; turn error satisfies ack wait; 3 s ack resend; duplicate terminal ignored; start/stop idempotent, stop = 1000; two 401s stop; close-code mapping; `answer`/`reset` encoding), `net/AdapterHttpTest`, `net/HostProberTest`, `settings/PairingUriTest`, `settings/SettingsMapperTest`, `settings/PairIntentRouterTest`, `service/FgsTypesTest`.
- **WP3:** `glasses/LatestFrameBufferTest`, `glasses/YuvLayoutTest`, `glasses/DefaultFrameSourceSelectorTest`, `audio/SttErrorMapperTest`, `audio/MediaKeyMapperTest`.

---

## 7. Testing strategy
| Level | Adapter (WP1) | Android (WP2/WP3) |
|---|---|---|
| Contract | schema examples + builder outputs validated with `jsonschema` | `ProtocolModelsTest` on the same examples |
| Unit | one test file per module (§5.8) | reducer, speech queue, wording, frame buffer, YUV, mappers, selector, pairing |
| Integration | adapter + **FakeAgentd over a real unix socket** + fake phone over a real WebSocket (§5.8) | `SessionOrchestratorTest` with every port faked; `AdapterClientTest` with MockWebServer |
| Process | `python -m glasses_adapter serve` spawned: stdout empty, `http.listening` on stderr, SIGTERM exit 0 | `./gradlew assembleDebug testDebugUnitTest` |
| Manual | `scripts/start-adapter.sh --fake-agentd`, then the phone; then real OpenValet | 1) phone camera + phone mic + fake agentd; 2) real OpenValet; 3) real glasses (Developer Mode); 20 turns watching Diagnostics; one confirm ("send a WhatsApp to …") answered by voice |

Definition of done (CLAUDE.md): `cd adapter && uv sync && uv run ruff check && uv run mypy && uv run pytest` passes, and `cd android && ./gradlew assembleDebug testDebugUnitTest` passes.

---

## 8. Latency budget (estimates; replace with TurnTimeline + adapter timings)
| Hop | p50 | Critical path |
|---|---|---|
| STT endpointing + final | 750 ms | yes |
| Frame capture + encode + PUT + atomic write | 120 ms | **no** (during speech) |
| `ask` → `ack`, → agentd `ask` | 5 ms | yes |
| OpenValet → Claude first text (warm session) | 1.5–2.5 s | yes |
| First sentence complete | +300 ms | yes |
| visual: `Read` tool round trip | +1.0–1.5 s (narration "Looking at the photo" is spoken meanwhile) | visual only |
| `speak` → phone → TTS start | 10 + 250 ms | yes |
| BT output | 150 ms | yes |
| **First audible: non-visual / visual (narration) / visual (answer)** | **≈ 3.0 s / ≈ 2.8 s / ≈ 4.3 s** | |

Levers outside the protocol: OpenValet's model/voice settings (owned by OpenValet), short STT silence window, keeping the voice brain warm (the first-run `warm`; OpenValet's own keep-alive).

---

## 9. Ops (WP4)

### 9.1 Adapter CLI contract WP4 relies on
- `uv run --project adapter glasses-adapter serve` runs the adapter (HTTP/WS on `GLASSES_PORT`, agentd client). Logs `{"msg":"http.listening","port":N}` on stderr; exits 2 if the port is busy.
- `uv run --project adapter glasses-adapter pair [--rotate] [--uri-only]` creates the token if missing and prints pairing info; `--rotate` takes effect live (sockets close 4401).
- `uv run --project adapter glasses-adapter fake-agentd --socket S --token-file F --script demo` runs the fake OpenValet.
- Token: `~/.glasses/token`. OpenValet runtime: `~/.mac-agent/run/agent.sock`, `~/.mac-agent/run/voice-token` (existence checked only; contents never printed).

### 9.2 Files
| Path | Content |
|---|---|
| `scripts/lib/env.sh` | `set -euo pipefail`; `REPO_ROOT`; `JAVA_HOME=$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home`; `ANDROID_HOME=/opt/homebrew/share/android-commandlinetools`, `ANDROID_SDK_ROOT`; `PATH` with `$ANDROID_HOME/platform-tools` first, cmdline-tools, JDK; `MAC_HOME=${MAC_HOME:-$HOME/.mac-agent}`; helpers `log`, `warn`, `die`, `need <cmd>` |
| `scripts/setup-mac.sh` | idempotent, no sudo: brew packages if missing (openjdk@17, gradle, uv, cask android-commandlinetools); SDK licenses + `platform-tools`, `platforms;android-35`, `build-tools;35.0.0` if missing; write `android/local.properties` (`sdk.dir`; generated, git-ignored); `uv sync` in `adapter/`; `glasses-adapter pair` to create the token; **OpenValet check**: `~/Applications/OpenValet.app` present, `agent.sock` present, `voice-token` present (yes/no only), LaunchAgent `com.mac-agent.services` loaded; print firewall state (`socketfilterfw --getglobalstate`) and the allow hint for uv's Python |
| `scripts/build-apk.sh [--test] [--clean]` | `./gradlew :app:assembleDebug` (+ `testDebugUnitTest`); copy to `dist/glasses-debug.apk`; print size + sha256 |
| `scripts/install-apk.sh [-s SERIAL] [--pair] [--launch]` | build if missing; device checks; `adb install -r -g`; `--pair`: `URI=$(uv run --project adapter glasses-adapter pair --uri-only)` then `adb shell "am start -n dev.openvalet.glasses/.MainActivity -a dev.openvalet.glasses.PAIR --es pair_uri '$URI'"`; reminders (Developer Mode, Samsung "Never sleeping apps"). Only the user runs it (needs a phone) |
| `scripts/start-adapter.sh [--fake-agentd] [--rotate-token] [-- args]` | sources `adapter/.env` if present; `uv sync` if needed; refuses if 7717 is busy (shows PID via `lsof`); prints LAN IPs + pairing hint; checks OpenValet (warns, does not refuse, if `agent.sock` is missing: the adapter reports `offline` and keeps retrying); default `exec caffeinate -i uv run --project adapter glasses-adapter serve`; `--fake-agentd`: temp dir with socket + token file, starts the fake in the background (killed on exit), exports `GLASSES_AGENT_SOCKET`, `GLASSES_AGENT_TOKEN_FILE`, `GLASSES_FRAMES_DIR` (temp), runs the adapter in the foreground |
| `scripts/test-all.sh` | adapter checks (ruff, mypy, pytest) then `./gradlew assembleDebug testDebugUnitTest` |
| `README.md` | requirements (OpenValet installed and its services running) → setup → build/install with `--pair` → Developer Mode → `start-adapter.sh` → use (push-to-talk, media button, answering a confirm by voice) → test without OpenValet (`--fake-agentd`) → troubleshooting (firewall prompt for Python, client isolation, IP change, 401, "OpenValet isn't running", "OpenValet was updated", audio route, battery) → security notes → privacy (frames in OpenValet's workspace, newest 20, 1 h) → layout pointer |
| `docs/architecture.html` | rewritten for the adapter architecture: system context (glasses → phone → adapter → OpenValet agentd), one-turn sequence with streaming `speak` and a confirm, adapter components, Android components, failure states (OpenValet offline/incompatible). Glasses / Glasses Adapter / OpenValet names only |
| `.gitignore` (root) | already updated by this plan: `adapter/.venv/`, `__pycache__/`, `.pytest_cache/`, `.ruff_cache/`, `.mypy_cache/` |
| `docs/plan/openvalet.patch` | **not written** (no OpenValet change needed, §0.1) |

---

## 10. Security summary
- LAN side: bearer token on every route except `/health`; constant-time SHA-256 compare; 10 failures/60 s lock an IP out; token never in a URL (except the USB pairing URI), log or `/health`; rotation live (4401). `Origin` refused (blocks browser CSRF / DNS rebinding). Plain `ws://` on home Wi-Fi only; TLS phase 2.
- OpenValet side: the adapter reads the **voice** token file at connect time and never logs, stores, copies or sends it anywhere but agentd's private socket (0600, same uid). It never sends `voice_settings`, `set_name`, `set_language`, `stop_other`, `sleep` or `handoff`. It never edits OpenValet's repo, config or state files.
- Authority: Glasses gets exactly the power of OpenValet's own voice client. OpenValet's safety gate decides what needs confirmation; Glasses only relays the question and the user's answer, classifies conservatively (silence or unclear short answer = **no**), and a "stop" during a confirm runs OpenValet's own cancel sequence (deny → revoke_all → interrupt).
- Pairing intents: browsable `glasses://pair` ignored; the explicit PAIR intent always shows a confirmation screen.
- Files: frame names come only from validated ids; uploads checked for size and JPEG magic; frames live in OpenValet's voice workspace (0700 `glasses/frames`), newest 20 / 1 h, never logged. Transcripts logged only at `debug`.
- Prompt injection: the only sender is the authenticated phone; OpenValet's gate applies to every outward action regardless of what was said.

---

## 11. Work packages (exactly four, parallel, disjoint files)

Rules for all packages:
- A package edits **only** the files it owns. Nobody edits `protocol/`, `CLAUDE.md`, `docs/plan/*.md` or anything under `~/OpenValet`; a needed change is reported, not made.
- WP2 and WP3 code against §11.5 **exactly as written**; the Android build passes only once both are merged.
- No package runs `adb install` (no phone is connected).

### 11.1 WP1: adapter
- **Owns** all of `adapter/` (§5): `pyproject.toml`, `uv.lock`, `.python-version`, `.env.example`, `src/glasses_adapter/**`, `tests/**`.
- **Consumes:** `protocol/PROTOCOL.md`, `protocol/schemas/*` (tests read `../protocol/schemas`), `docs/plan/OPENVALET-INTEGRATION.md` (agentd API facts). Does not import or run OpenValet code; tests use `FakeAgentd`.
- **Provides:** the CLI contract (§9.1) and the APIs in §5.
- **Done when:** `cd adapter && uv sync && uv run ruff check && uv run mypy && uv run pytest` passes.

### 11.2 WP2: android-foundation
- **Owns:** `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/gradle.properties`, `android/gradle/libs.versions.toml`, `android/gradle/wrapper/*`, `android/gradlew`, `android/gradlew.bat`, `android/app/build.gradle.kts`, `android/app/proguard-rules.pro`, `android/app/src/main/AndroidManifest.xml`, `android/app/src/main/res/**`; Kotlin `dev/openvalet/glasses/GlassesApp.kt`, `AppGraph.kt`, `MainActivity.kt`, and packages `core/`, `net/`, `settings/`, `service/`, `ui/`; tests under `app/src/test/java/dev/openvalet/glasses/{core,net,settings,service}/**`.
- **Implements:** everything in §11.5 marked WP2, incl. `AdapterGateway` in `net/AdapterClient.kt`, `ScreenTriggerSource`, `NotificationTriggerSource`.
- **Consumes from WP3:** `GlassesModule` / `AudioModule` constructors and properties, `GlassesRegistration`, `GlassesDiagnostics`, `AudioDiagnostics` (§11.5).
- **Must declare** every dependency and permission WP3 needs (§6.1, §6.2).
- **Wrapper:** generate Gradle 8.14.3 wrapper files in an empty temp dir with brew Gradle and copy them in.
- **Done when:** WP2's tests pass with fakes; `./gradlew assembleDebug testDebugUnitTest` passes once merged with WP3.

### 11.3 WP3: android-io
- **Owns:** `android/app/src/main/java/dev/openvalet/glasses/glasses/**`, `android/app/src/main/java/dev/openvalet/glasses/audio/**`, `android/app/src/test/java/dev/openvalet/glasses/{glasses,audio}/**`.
- **Implements:** `FrameSource`, `FrameSourceSelector`, `SpeechToText`, `AudioRoute`/`RouteHandle`, `SpeechOutput`, `TriggerSource` (media buttons), `GlassesLink`, `GlassesRegistration`, and the module classes in §11.5.
- **Consumes:** `core/Ports.kt`, `core/Infra.kt`, `settings/GlassesSettings.kt` (WP2).
- **Must not** edit Gradle or the manifest; missing dependencies/permissions are reported to WP2.
- **Done when:** WP3's unit tests pass and the merged build passes.

### 11.4 WP4: ops + docs
- **Owns:** `scripts/**` (incl. `scripts/lib/env.sh`), `README.md`, `docs/architecture.html`; writes the generated `android/local.properties` from `setup-mac.sh`. Writes `docs/plan/openvalet.patch` **only if** a later finding makes an OpenValet change unavoidable (currently none).
- **Consumes:** §9.1 CLI contract, PROTOCOL §10 pairing, build output `android/app/build/outputs/apk/debug/app-debug.apk`.
- **Done when:** every script supports `--help` and is idempotent; `shellcheck`-clean if installed; `bash -n` passes on all scripts; `architecture.html` uses only Glasses / Glasses Adapter / OpenValet names and matches this plan.

### 11.5 Shared Kotlin contracts (full signatures)

**`core/Infra.kt` (WP2)**
```kotlin
package dev.openvalet.glasses.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

interface Logger {
    fun d(tag: String, msg: String)
    fun i(tag: String, msg: String)
    fun w(tag: String, msg: String, t: Throwable? = null)
    fun e(tag: String, msg: String, t: Throwable? = null)
}

interface Clock {
    /** Wall clock, epoch ms (frame_captured_at). */
    fun nowMs(): Long
    /** Monotonic ms (timelines, timeouts). */
    fun elapsedMs(): Long
}

interface DispatcherProvider {
    val main: CoroutineDispatcher
    val core: CoroutineDispatcher      // single-threaded actor dispatcher
    val default: CoroutineDispatcher
    val io: CoroutineDispatcher
}

object DefaultDispatchers : DispatcherProvider {
    override val main: CoroutineDispatcher = Dispatchers.Main.immediate
    override val core: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
    override val default: CoroutineDispatcher = Dispatchers.Default
    override val io: CoroutineDispatcher = Dispatchers.IO
}
```

**`core/Ports.kt` (WP2 owns; WP3 implements Frames, Speech to text, Audio route, Speech output, Triggers (media buttons), Glasses link; WP2 `net/` implements Adapter)**
```kotlin
package dev.openvalet.glasses.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// ---------- Frames (WP3) ----------
enum class FrameSourceKind { GLASSES_STREAM, GLASSES_PHOTO, PHONE_CAMERA }

class EncodedFrame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    /** Clock.nowMs() at capture. */
    val capturedAtMs: Long,
    val source: FrameSourceKind,
)

interface FrameSource {
    val kind: FrameSourceKind
    /** Newest frame as JPEG (long edge <= settings.maxEdge), or null if none is available.
     *  Main-safe; never throws except CancellationException. */
    suspend fun capture(): EncodedFrame?
}

interface FrameSourceSelector {
    /** Non-blocking choice for a new turn; null = text-only turn. */
    fun select(): FrameSource?
}

// ---------- Speech to text (WP3, phone SpeechRecognizer) ----------
sealed interface SttResult {
    data class Partial(val text: String) : SttResult
    /** text may be empty (nothing heard). */
    data class Final(val text: String, val confidence: Float?) : SttResult
}

enum class SttErrorKind { NO_PERMISSION, UNAVAILABLE, BUSY, NETWORK, AUDIO, TIMEOUT, OTHER }

class SttException(val kind: SttErrorKind, message: String? = null, cause: Throwable? = null) :
    Exception(message, cause)

interface SpeechToText {
    /** True when a recognizer exists on this device and RECORD_AUDIO is granted. */
    val isAvailable: Boolean
    /** Cold flow. Collecting starts recognition; emits zero or more Partial, then exactly one Final,
     *  then completes. Recognition stops by itself after [maxMs] (the last Partial becomes Final).
     *  Fails with SttException. Cancelling the collector aborts recognition. */
    fun listen(languageTag: String, maxMs: Long): Flow<SttResult>
    /** Ask the active listen() to stop capturing and emit Final within ~1 s. Thread-safe; no-op if idle. */
    fun finish()
}

// ---------- Audio route (WP3) ----------
enum class InputRouteKind { GLASSES_SCO, PHONE_MIC }

interface RouteHandle : AutoCloseable {
    val kind: InputRouteKind
    /** Idempotent, non-blocking; restores the previous audio mode/device. */
    override fun close()
}

interface AudioRoute {
    /** Try Bluetooth SCO to the glasses for <= 1500 ms, else PHONE_MIC.
     *  Never throws except CancellationException. */
    suspend fun acquireInput(): RouteHandle
}

// ---------- Speech output (WP3, phone TextToSpeech) ----------
enum class Earcon { LISTEN, SENT, ERROR }

interface SpeechOutput {
    /** Speak one utterance on the current output (glasses when connected). Suspends until it has
     *  been spoken. Returns false if TTS is unavailable or failed. Cancellation stops it at once. */
    suspend fun speak(text: String): Boolean
    /** Fire-and-forget short tone on the current output. */
    fun earcon(kind: Earcon)
}

// ---------- Triggers (WP3: media buttons; WP2: screen + notification) ----------
enum class TriggerKind { PRESS, RELEASE, TOGGLE, INTERRUPT }
enum class TriggerOrigin { SCREEN, NOTIFICATION, MEDIA_BUTTON }
data class Trigger(val kind: TriggerKind, val origin: TriggerOrigin)

interface TriggerSource {
    /** Hot flow; emits only while the session runs. */
    val triggers: Flow<Trigger>
}

// ---------- Glasses link (WP3) ----------
sealed interface GlassesStatus {
    data object SdkUnavailable : GlassesStatus
    data object NotRegistered : GlassesStatus
    data object NoDevice : GlassesStatus
    data object Connecting : GlassesStatus
    data class Ready(val streaming: Boolean) : GlassesStatus
    data class Paused(val reason: String) : GlassesStatus
    data class Error(val message: String) : GlassesStatus
}

interface GlassesLink {
    val status: StateFlow<GlassesStatus>
    /** Starts the DAT session loop in [scope]; returns immediately; idempotent. */
    fun start(scope: CoroutineScope)
    /** Stops the session and releases the camera. Idempotent. */
    fun stop()
}

// ---------- Adapter link (WP2 net/ implements; core consumes) ----------
enum class DisconnectReason { NETWORK, AUTH, PROTOCOL, SUPERSEDED, SHUTDOWN, LOCKED_OUT }

enum class BackendState { CONNECTING, ONLINE, OFFLINE, UNAUTHORIZED, INCOMPATIBLE, UNKNOWN }

/** The adapter's link to OpenValet (PROTOCOL §4.9). */
data class BackendInfo(val state: BackendState, val detail: String?, val api: String?)

sealed interface LinkStatus {
    data object Unpaired : LinkStatus
    data object Connecting : LinkStatus
    data class Connected(
        val adapterVersion: String,
        val backend: BackendInfo,
        val turnTimeoutMs: Long,
        val confirmWindowMs: Long,
    ) : LinkStatus
    data class Disconnected(val reason: DisconnectReason, val retryInMs: Long?) : LinkStatus
}

data class AskRequest(
    val turnId: String,
    val text: String,
    val hasFrame: Boolean,
    val frameCapturedAtMs: Long?,
    val languageTag: String,
    val sttConfidence: Float?,
)

enum class TurnState { STARTED, TOOL, WAITING_DESKTOP, SLOW, UNKNOWN }
enum class SpeakSource { ANSWER, SAY, NARRATION, UNKNOWN }

sealed interface AdapterEvent {
    val turnId: String?
    data class Acked(override val turnId: String, val duplicate: Boolean) : AdapterEvent
    data class Status(override val turnId: String, val state: TurnState, val tool: String?, val text: String?) : AdapterEvent
    data class Speak(override val turnId: String, val index: Int, val text: String, val source: SpeakSource) : AdapterEvent
    /** receivedAtMs = Clock.elapsedMs() when the phone decoded it (expiresInMs counts from then). */
    data class Confirm(
        override val turnId: String, val questionId: String, val prompt: String,
        val summary: String, val target: String, val expiresInMs: Long, val receivedAtMs: Long,
    ) : AdapterEvent
    /** outcome is passed through as a string (approved, denied, changed, answered, expired, skipped, cancelled, ...). */
    data class ConfirmClosed(override val turnId: String, val questionId: String, val outcome: String) : AdapterEvent
    /** Terminal. */
    data class Reply(override val turnId: String, val text: String, val chunks: Int, val interrupted: Boolean) : AdapterEvent
    /** Terminal when turnId != null. */
    data class Failed(
        override val turnId: String?, val code: String, val message: String,
        val retryable: Boolean, val agentKind: String?,
    ) : AdapterEvent
    data class Backend(val info: BackendInfo) : AdapterEvent { override val turnId: String? get() = null }
}

class AdapterUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface AdapterGateway {
    val link: StateFlow<LinkStatus>
    /** Hot (replay 0, extraBufferCapacity 256). Terminal events are emitted once per turnId (duplicates
     *  filtered) and re-emitted on start() until consumed(). */
    val events: SharedFlow<AdapterEvent>
    /** Launch the connection supervisor in [scope] (the service scope). Idempotent. */
    fun start(scope: CoroutineScope)
    /** Close the socket with 1000 and stop the supervisor. Idempotent. */
    fun stop()
    /** Mark a terminal event as handled so it is not re-emitted. */
    fun consumed(turnId: String)
    /** Skip the backoff wait and connect now. Non-blocking. */
    fun connectNow()
    /** PUT /v1/frames/{turnId}. Keeps frame.jpeg until the turn's terminal message or cancel and re-PUTs
     *  the identical bytes after a reconnect/reset or a failed attempt.
     *  Throws AdapterUnavailableException or IOException (first attempt only). Cancellable. */
    suspend fun uploadFrame(turnId: String, frame: EncodedFrame)
    /** Queues the ask on the socket (waits <= 5 s for a link); resends are handled internally.
     *  Throws AdapterUnavailableException. */
    suspend fun ask(request: AskRequest)
    /** Fire-and-forget cancel. */
    fun cancel(turnId: String)
    /** Fire-and-forget answer to an open confirm. At least one of text/approved is non-null. */
    fun answer(turnId: String, questionId: String, text: String?, approved: Boolean?)
    /** Fire-and-forget reset (fresh OpenValet voice session). */
    fun reset(hard: Boolean)
}

// ---------- Orchestrator wiring (WP2) ----------
data class SessionDeps(
    val frames: FrameSourceSelector,
    val stt: SpeechToText,
    val route: AudioRoute,
    val speech: SpeechOutput,
    val adapter: AdapterGateway,
    val glasses: GlassesLink,
    val triggers: List<TriggerSource>,
)
```

**`settings/GlassesSettings.kt` (WP2 owns; WP3 reads)**
```kotlin
package dev.openvalet.glasses.settings

enum class FrameMode { AUTO, STREAM, PHOTO, PHONE, OFF }
enum class YuvOverride { AUTO, NV12, NV21, I420 }
enum class VideoQualitySetting { LOW, MEDIUM, HIGH }

data class AdapterEndpoint(val hosts: List<String>, val port: Int, val name: String?)

data class GlassesSettings(
    val endpoint: AdapterEndpoint? = null,
    val language: String = "en-US",
    val frameMode: FrameMode = FrameMode.AUTO,
    val phoneCameraFallback: Boolean = true,
    val videoQuality: VideoQualitySetting = VideoQualitySetting.MEDIUM,
    val fps: Int = 7,                       // one of 2, 7, 15, 24, 30
    val yuvOverride: YuvOverride = YuvOverride.AUTO,
    val jpegQuality: Int = 80,
    val maxEdge: Int = 1280,
    val mediaButtons: Boolean = true,
    val speakNarration: Boolean = true,
    val speechRate: Float = 1.0f,           // TextToSpeech.setSpeechRate
)
```

**`glasses/GlassesModule.kt` (WP3 owns; AppGraph calls it).** Constructor parameters and public property names/types are the contract; initializers omitted.
```kotlin
package dev.openvalet.glasses.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.FrameSourceSelector
import dev.openvalet.glasses.core.GlassesLink
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

enum class RegistrationStatus { SDK_UNAVAILABLE, UNAVAILABLE, AVAILABLE, REGISTERING, REGISTERED, UNREGISTERING }
enum class GlassesPermission { CAMERA }
enum class GlassesPermissionState { GRANTED, DENIED, UNKNOWN }

interface GlassesRegistration {
    val state: StateFlow<RegistrationStatus>
    val isDevMode: Boolean
    fun startRegistration(activity: Activity)
    fun startUnregistration(activity: Activity)
    /** Returns true if the intent was a DAT callback and was consumed. */
    fun handleIntent(intent: Intent): Boolean
    suspend fun permission(p: GlassesPermission): GlassesPermissionState
    fun permissionContract(): ActivityResultContract<GlassesPermission, GlassesPermissionState>
}

data class GlassesDiagnostics(
    val session: String,
    val stream: String,
    val yuvLayout: String,
    val fps: Float,
    val lastFrameAgeMs: Long?,
    val lastPreviewJpeg: ByteArray?,
)

class GlassesModule(
    context: Context,
    appScope: CoroutineScope,           // runs Wearables.initialize off the main thread
    settings: StateFlow<GlassesSettings>,
    dispatchers: DispatcherProvider,
    clock: Clock,
    log: Logger,
) {
    val link: GlassesLink
    val registration: GlassesRegistration
    val frameSources: FrameSourceSelector
    val diagnostics: StateFlow<GlassesDiagnostics>
}
```

**`audio/AudioModule.kt` (WP3 owns; AppGraph calls it).** Same convention.
```kotlin
package dev.openvalet.glasses.audio

import android.content.Context
import dev.openvalet.glasses.core.AudioRoute
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.InputRouteKind
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.SpeechOutput
import dev.openvalet.glasses.core.SpeechToText
import dev.openvalet.glasses.core.TriggerSource
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.flow.StateFlow

data class AudioDiagnostics(
    val route: InputRouteKind?,
    val recognizerAvailable: Boolean,
    val onDeviceRecognizer: Boolean,
    val captureDevice: String?,         // e.g. "BT SCO: Ray-Ban Meta"
    val ttsReady: Boolean,
    val ttsEngine: String?,
    val mediaSessionActive: Boolean,
)

class AudioModule(
    context: Context,
    settings: StateFlow<GlassesSettings>,
    dispatchers: DispatcherProvider,
    log: Logger,
) {
    val route: AudioRoute
    val stt: SpeechToText
    val speech: SpeechOutput
    val triggers: TriggerSource          // media buttons
    val diagnostics: StateFlow<AudioDiagnostics>
    /** GlassesSessionService.onCreate: init TTS, activate the media session. Non-blocking. */
    fun start()
    /** GlassesSessionService.onDestroy: release TTS, recognizer, media session, route. */
    fun stop()
}
```

`AppGraph` wiring (WP2), for reference:
```kotlin
val settings = SettingsRepository(app, applicationScope)
val tokens = TokenStore(app)
val http = HttpClients { tokens.current() }
val network = NetworkMonitor(app)
val glasses = GlassesModule(app, applicationScope, settings.settings, DefaultDispatchers, clock, log)
val audio = AudioModule(app, settings.settings, DefaultDispatchers, log)
val adapter = AdapterClient(http, settings, tokens, network, DefaultDispatchers, clock, log)
val screenTriggers = ScreenTriggerSource()
val notificationTriggers = NotificationTriggerSource()
val orchestrator = SessionOrchestrator(
    SessionDeps(glasses.frameSources, audio.stt, audio.route, audio.speech, adapter, glasses.link,
                listOf(screenTriggers, notificationTriggers, audio.triggers)),
    settings.settings, DefaultDispatchers, clock, log)
```

---

## 12. Risks and open questions
| # | Risk / question | Mitigation |
|---|---|---|
| R1 | OpenValet's voice app switched to `remote` brain mode shares `voice:local` with Glasses (D1) | One persistent hello (no churn); `E_BACKEND_BUSY` wording; clean fix = dedicated conversation in agentd (deferred) |
| R2 | agentd API changes (live agentd runs a release snapshot; app and daemon update together, Glasses does not) | Pinned `1.3`; `incompatible` state + clear phone wording; all agentd specifics isolated in `agent/protocol.py`; `test_protocol.py` documents the assumed shapes |
| R3 | agentd ignores `attachments`; the frame reaches the model only via the path in the text | Note snapshot-tested; the path is inside the voice cwd (no escalation); attachments added when the file exists, for the day OpenValet honours them |
| R4 | Race: the agent reads the frame before the upload lands | Upload starts at press and normally finishes during STT; the note tells the agent to retry once; `frame.missing` logged after 5 s |
| R5 | First voice hello migrates OpenValet's local session into `voice:local` | First-run `warm` + `reset` (flag in `~/.glasses/state.json`), configurable |
| R6 | 10 s confirm window vs prompt TTS + STT on the M13 | Current chunk cut at once; listen ends 1.5 s before expiry; screen Yes/No; silence = no (safe default) |
| R7 | YUV layout of DAT frames on the M13 (assumed NV12) | size-based detection, override + colour-check preview, photo fallback |
| R8 | A glasses tap may not reach our MediaSession while Meta AI is installed | screen + notification triggers; Diagnostics shows media session state |
| R9 | Samsung `SpeechRecognizer` with screen off; battery management kills the FGS | microphone FGS started in the foreground; battery exemption + "Never sleeping apps"; Wi-Fi lock |
| R10 | macOS firewall prompt for uv's Python, router client isolation | `setup-mac.sh` prints firewall state and the allow hint; the app's Test distinguishes timeout/refused/401 |
| R11 | macsvc restarts rotate the voice token mid-session | token re-read at every connect; `unauthorized` = retry, not fatal |
| R12 | OpenValet's voice persona assumes the Mac speaker | per-ask note says the user is on camera glasses |
| Q1–Q3 | D1–D3 in §0.2 | user decisions, none blocks v1 |
