# Glasses — Ray-Ban Meta glasses → Android → Mac → OpenValet

Glasses makes Ray-Ban Meta glasses the hands-free UI for **OpenValet**, the user's own Mac assistant.
The glasses' camera (Meta DAT) and Bluetooth mic/speakers connect to the **Glasses Android app** (Samsung Galaxy M13). The app sends the spoken question plus one JPEG frame over home Wi-Fi to the **Glasses Adapter** on the Mac. The adapter is only an adapter: it speaks OpenValet's agentd API (Claude agent loop, tools, memory, safety gate) and streams the answer back sentence by sentence for the phone to speak on the glasses.

Read `docs/plan/PLAN.md` (design), `protocol/PROTOCOL.md` (wire contract) and `docs/plan/OPENVALET-INTEGRATION.md` (agentd API facts) before changing code.

## Naming rules
- Product: **Glasses**. Android app: **Glasses** (package `dev.openvalet.glasses`). Mac process: **Glasses Adapter** (`adapter/`, Python package `glasses_adapter`, CLI `glasses-adapter`). Backend: **OpenValet** (its agentd brain API).
- OpenValet lives at `~/OpenValet` (installed app `~/Applications/OpenValet.app`, runtime `~/.mac-agent`). **Never modify anything under `~/OpenValet` from this repo**, and never import its code at runtime: the adapter has its own agentd client written from the documented API. If an OpenValet change is truly unavoidable, write it as a minimal unified diff at `docs/plan/openvalet.patch` with a rationale, and keep Glasses working without it.
- Original work: do not copy code from, name, credit or link any other open-source project this idea resembles. Third-party libraries are named only where they are dependencies (Meta Wearables DAT SDK, OkHttp, aiohttp, …).

## Folder structure (keep it this way)
```
Ray-Ban/
├── CLAUDE.md               this file: rules + layout
├── README.md               user-facing quick start
├── docs/
│   ├── architecture.html   HLD diagrams (keep in sync with the code)
│   └── plan/               PLAN.md (design), OPENVALET-INTEGRATION.md (agentd facts), REVIEW-*.md, FINAL-REVIEW.md (review notes),
│                           openvalet.patch (only if an OpenValet change is ever unavoidable)
├── protocol/
│   ├── PROTOCOL.md         single source of truth: phone ⇄ adapter messages + how the adapter uses agentd
│   └── schemas/            JSON Schemas (draft 2020-12), one per message; their `examples` are the shared test fixtures
├── adapter/                Glasses Adapter — Python 3.12 + asyncio + aiohttp, uv project, runs on the Mac
│   ├── pyproject.toml, uv.lock, .python-version, .env.example
│   ├── src/glasses_adapter/
│   │   ├── __main__.py     CLI: serve | pair | fake-agentd
│   │   ├── app.py          wiring only, no logic
│   │   ├── config.py       env + paths; nothing else reads os.environ
│   │   ├── log.py          JSON logs to stderr, token redaction
│   │   ├── core/           pure domain: pipeline, turns, frames, speech segmenter, confirm classifier, wire, ports
│   │   ├── agent/          OpenValet agentd client (unix socket NDJSON, voice token, session/reconnect)
│   │   ├── auth/           LAN bearer token, guard, pairing
│   │   ├── http/           HTTP routes (health, frame upload, status)
│   │   ├── ws/             WebSocket hub (devices, seq/replay, heartbeat)
│   │   ├── storage/        sweeper (frames, turns, lockouts)
│   │   └── devtools/       fake agentd (tests + running without OpenValet)
│   └── tests/              pytest, mirrors src/ (+ integration/); talks to the fake agentd over a real unix socket
├── android/                Glasses app — Gradle (Kotlin DSL) project
│   ├── gradle/libs.versions.toml   all dependency versions live here
│   └── app/src/main/java/dev/openvalet/glasses/
│       ├── GlassesApp.kt, MainActivity.kt, AppGraph.kt (manual DI wiring, the only place concrete classes meet)
│       ├── core/           SessionOrchestrator + reducer + speech queue + ports (pure Kotlin: no android.*, androidx.*, com.meta.*, okhttp3.*)
│       ├── glasses/        Meta DAT SDK + frame sources: registration, camera stream, frame buffer, encoder, phone-camera fallback
│       ├── audio/          BT SCO routing, phone speech-to-text, phone TTS, earcons, media-button triggers
│       ├── net/            adapter client (WebSocket + HTTP), protocol models
│       ├── service/        foreground service hosting the session
│       ├── settings/       DataStore + encrypted token + pairing
│       └── ui/             Jetpack Compose screens
│   (unit tests in app/src/test mirror these packages)
├── scripts/                setup, build, install, run helpers (bash, idempotent)
│   └── lib/                shared env.sh sourced by every script
└── dist/                   built APKs (git-ignored)
```
New code goes in the folder that owns that concern. Do not create new top-level folders, and do not put Android code in `adapter/` or vice versa. If a new concern truly needs a new folder, add it to the tree above in the same change.

## Engineering rules
- **Protocol first.** Any change to a phone ⇄ adapter message updates `protocol/PROTOCOL.md` + its schema, then both sides, in one change.
- **OpenValet is the brain.** Intelligence, tools, memory and safety decisions stay in OpenValet. The adapter maps messages and streams; it never answers questions itself and never bypasses OpenValet's confirmation gate.
- **Async everywhere.** Android: Kotlin coroutines + Flow; nothing blocks the main thread; camera, encoding, STT and network run concurrently. Adapter: one asyncio loop; no blocking calls on it (file writes via `asyncio.to_thread`); phone and agentd handlers never wait on each other.
- **Fast first word.** Frame upload overlaps STT; the ask never waits for the frame; the adapter forwards each completed sentence at once and the phone speaks it immediately.
- **Send one frame per question**, not video. Keep only the newest frame in memory.
- **Security:** every adapter route except `/health` requires the bearer token (`Authorization` header, never logged). The adapter connects to agentd only as a `voice` client with the token file OpenValet writes, never logs or copies that token, and never sends OpenValet settings ops (`voice_settings`, `set_name`, `set_language`) or `stop_other`.
- Android: minSdk 29, target/compile 35, Kotlin + Compose, Meta DAT SDK from Maven Central (`com.meta.wearable:mwdat-*`), Developer Mode (application ID `0`), analytics opt-out on.
- Keep files small and single-purpose; interfaces at package boundaries so `core/` (both sides) is unit-testable with fakes.

## Build & run
- Toolchain (already on this Mac): `JAVA_HOME=$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home`, `ANDROID_HOME=/opt/homebrew/share/android-commandlinetools`, `uv` (Python 3.12 managed by uv).
- Adapter: `cd adapter && uv sync && uv run ruff check && uv run mypy && uv run pytest`. Run: `scripts/start-adapter.sh` (needs OpenValet's services running) or `scripts/start-adapter.sh --fake-agentd` (no OpenValet).
- Android APK: `scripts/build-apk.sh` → `dist/glasses-debug.apk`. Install: `scripts/install-apk.sh` (adb over USB; only when a phone is connected).
- Before calling work done: the adapter checks above pass in `adapter/` and `./gradlew assembleDebug testDebugUnitTest` passes in `android/`.
