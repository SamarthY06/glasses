# Glasses

Ray-Ban Meta glasses as the hands-free UI for **OpenValet**, your Mac assistant.

You press and talk. The **Glasses** Android app takes your question from the glasses' mic and one photo from
the glasses' camera, then sends both over home Wi-Fi to the **Glasses Adapter** on your Mac. The adapter passes
them to OpenValet's backend (agentd: the Claude agent loop, tools, memory and safety gate) and streams the
answer back sentence by sentence. The phone speaks each sentence on the glasses as soon as it arrives.

```
glasses (camera + mic) ─BT─▶ Glasses app (Android) ─Wi-Fi─▶ Glasses Adapter (Mac) ─unix socket─▶ OpenValet agentd
glasses speakers ◀─BT─ phone TTS ◀──── spoken sentences ◀──── streamed answer ◀───────────────┘
```

This project is only an adapter. OpenValet decides what to answer, which tools to use, and when to ask before it acts.
It never changes OpenValet's code or settings.

The design is in [`docs/architecture.html`](docs/architecture.html) and [`docs/plan/PLAN.md`](docs/plan/PLAN.md).
The wire contract is in [`protocol/PROTOCOL.md`](protocol/PROTOCOL.md).

---

## Requirements

| What | Notes |
|---|---|
| Mac (Apple silicon) with **OpenValet** installed | `~/Applications/OpenValet.app`. Its background services (the `com.mac-agent.services` LaunchAgent) must be running. They keep running even when the OpenValet window is closed. |
| Android phone, Android 10 or newer (arm64) | Built and tested for a Samsung Galaxy M13 (Android 12 to 14). |
| Ray-Ban Meta glasses | Paired with the **Meta AI** app on the phone. The app also works without glasses: it falls back to the phone's camera and mic. |
| Phone and Mac on the same Wi-Fi | The phone must be able to reach the Mac on TCP port **7717**. |
| USB cable | Only for installing the app and pairing. |

Homebrew is required. `scripts/setup-mac.sh` installs the rest: JDK 17, Gradle, uv, and the Android command-line tools.

## Quick start

### 1. Set up the Mac (once)
```bash
scripts/setup-mac.sh
```
Safe to run again at any time. It never uses `sudo`. It installs the toolchain and the Android SDK packages,
writes `android/local.properties`, prepares the adapter's Python environment, and creates the LAN token
(`~/.glasses/token`). It then checks OpenValet and prints **yes/no** for each item: app installed, services
loaded, agentd socket, voice token. Add `--check` to report without changing anything.

### 2. Make sure OpenValet is running
Open OpenValet once, or check that its services are loaded. `setup-mac.sh` and `start-adapter.sh` both report:
```
    OpenValet services (LaunchAgent)   yes
    agentd socket (…/run/agent.sock)   yes
    voice token file present           yes
```

### 3. Build the app and install it with pairing
Connect the phone by USB with **Developer options → USB debugging** turned on, then:
```bash
scripts/build-apk.sh                # → dist/glasses-debug.apk   (add --test to run the unit tests)
scripts/install-apk.sh --pair       # installs, then sends this Mac's address + token over USB
```
The phone shows a confirmation screen with the Mac's name. Tap to save. The token never appears in the
terminal. With more than one device connected, add `-s <serial>`.

On the phone:
- **Meta AI app → Settings → Developer Mode: on.** Glasses uses Meta's Wearables Device Access Toolkit in Developer
  Mode, so no app registration with Meta is needed.
- Open Glasses and follow the onboarding checklist: permissions, glasses registration, camera permission on the glasses,
  battery exemption.
- Samsung: **Settings → Battery → Background usage limits → Never sleeping apps → add Glasses**, so the session
  survives with the screen off.

### 4. Start the adapter
```bash
scripts/start-adapter.sh
```
It runs in the foreground (Ctrl-C stops it) and keeps the Mac awake while it runs. It prints the Mac's LAN
addresses and the OpenValet status. If OpenValet isn't running yet, the adapter still starts, tells the phone
"offline", and connects as soon as OpenValet comes up.

Settings live in `adapter/.env` (copy `adapter/.env.example`). Values already set in your shell win.

### 5. Use it with the glasses
In Glasses, tap **Start**. The status chips should show the Mac link, **OpenValet online**, and the glasses.
- **Ask:** hold the Talk button (push-to-talk), or tap it once to start and once to stop. You can also press
  play/pause on the glasses (the Bluetooth media button) or use the notification's **Talk** action. Glasses
  captures a photo while you speak and sends your question the moment speech recognition finishes.
- **Listen:** the answer starts playing on the glasses after the first sentence arrives. Longer jobs (OpenValet
  using tools) say a short progress line such as "Looking at the photo".
- **Interrupt:** tap Talk while an answer is playing, or press next-track on the glasses.
- **Confirmations:** before an outward action (for example sending a message), OpenValet asks, for example
  "Send 'running late' to Sam, shall I go ahead?" Say **"yes"** or **"no"**, or tap Yes/No on the phone.
  OpenValet's window is **10 seconds**. Silence or an unclear answer counts as **no**. "Stop" or "cancel"
  stops the whole request. Saying something else (e.g. "no, send it to Alex") is passed on as a correction.
- **New conversation:** Settings → *Start a new conversation*.

## Try it without OpenValet
```bash
scripts/start-adapter.sh --fake-agentd
```
This starts the adapter against a bundled fake agentd that answers "I heard: …. Photo: yes/no.", word by word.
It also speaks a progress line and asks for a confirmation when your question contains "send". Use it to test the
phone, the glasses audio route and pairing before you involve OpenValet. Without glasses, set the app's frame
source to the phone camera.

## Script reference
Every script supports `--help`, is safe to run more than once, and uses the toolchain paths in `CLAUDE.md`
(shared in `scripts/lib/env.sh`).

| Script | What it does |
|---|---|
| `scripts/setup-mac.sh [--check] [--skip-brew] [--skip-sdk] [--skip-adapter]` | toolchain, SDK packages, `local.properties`, adapter env + LAN token, OpenValet and firewall report |
| `scripts/build-apk.sh [--test] [--clean] [-- gradle args]` | `:app:assembleDebug` (+ unit tests) → `dist/glasses-debug.apk`, prints size and SHA-256 |
| `scripts/install-apk.sh [-s SERIAL] [--pair] [--launch] [--rebuild]` | `adb install -r -g` (builds first if needed). `--pair` sends the pairing URI over USB |
| `scripts/start-adapter.sh [--fake-agentd] [--rotate-token] [--no-caffeinate] [-- serve args]` | runs the Glasses Adapter in the foreground |
| `scripts/test-all.sh [--skip-…]` | script self-test, adapter checks (ruff, mypy, pytest), Android build + unit tests |
| `scripts/test-scripts.sh [-v] [CASE…]` | self-test of these scripts against stub `adb`/`uv`/`gradlew` |

Pairing without USB: `uv run --project adapter glasses-adapter pair` prints the host, port and token. Type them into
the app's Pair screen.

## Troubleshooting
| Symptom | Fix |
|---|---|
| The phone can't reach the Mac (Test times out) | Same Wi-Fi network? Some routers isolate clients on guest networks: use the main network or turn off "AP/client isolation". Check the Mac's address in the `start-adapter.sh` output. |
| macOS asks whether "python3.12" may accept incoming connections | Click **Allow**. `setup-mac.sh` prints the firewall state and the exact binary to allow. If you clicked Deny, allow it under System Settings → Network → Firewall → Options. |
| The Mac's IP address changed | Nothing to do if it's still one of the addresses from pairing: the app probes all of them. Otherwise run `scripts/install-apk.sh --pair` again, or enter the new host by hand. |
| "Token rejected, re-pair" / HTTP 401 | The LAN token changed (`--rotate-token`, or `~/.glasses/token` was replaced). Pair again. |
| "OpenValet isn't running on your Mac." | OpenValet's services are stopped: open OpenValet. `scripts/setup-mac.sh --check` shows which part is missing. The adapter reconnects by itself. |
| "Glasses can't sign in to OpenValet." | The voice token is missing or was rotated by an OpenValet restart. The adapter re-reads it on every connect. If the message persists, restart OpenValet. |
| "OpenValet was updated. Update the Glasses adapter." | OpenValet's agentd API version changed (Glasses expects **1.3**). Update Glasses. The adapter retries once a minute and does nothing else until then. |
| "Your Mac is busy with another voice request." | OpenValet's own voice app is answering on the same voice conversation (only if its brain mode is `remote`). Wait, or ask again. |
| "Claude isn't signed in on your Mac." and similar | That's OpenValet reporting a Claude CLI problem. Fix it in OpenValet, not in Glasses. |
| Answers play on the phone speaker, or the mic is the phone's | Check that the glasses are connected as a Bluetooth headset. Glasses routes the mic through Bluetooth SCO when the glasses are connected. The Diagnostics screen shows the audio route. |
| The session stops with the screen off | Add Glasses to Samsung's *Never sleeping apps* and grant the battery exemption from onboarding. |
| Port 7717 already in use | `start-adapter.sh` names the process holding it. Stop that process, or set `GLASSES_PORT` in `adapter/.env`. |

Logs: the adapter writes JSON lines to stderr. `GET /v1/status` (with the bearer token) shows connected phones,
the OpenValet link, open turns and recent log lines.

## Security notes
- The LAN side is protected by a bearer token (`~/.glasses/token`, 0600). Every route except `/health` requires it.
  The adapter never logs the token. Requests from browsers (with an `Origin` header) are refused. Repeated failures
  lock an IP out. Traffic is plain `ws://` and `http://`, so use it on your home network only.
- On the OpenValet side the adapter connects to agentd's private unix socket as the same macOS user, using
  OpenValet's **voice** token file. It reads that file at each connect and never logs, copies or prints it.
  The scripts only check that the file exists. The adapter never changes OpenValet settings
  (`voice_settings`, `set_name`, `set_language`) and never stops other OpenValet conversations.
- Glasses has exactly the power of OpenValet's own voice client. OpenValet's safety gate decides what needs a
  confirmation. Glasses relays the question and your answer, and treats anything unclear as "no".

## Privacy
- Each question sends **one** JPEG, never video. The adapter stores it in OpenValet's voice workspace
  (`~/.mac-agent/workspace/glasses/frames/`, folder 0700) so that OpenValet's agent can open it. It keeps only
  the **newest 20** photos, deletes anything **older than 1 hour**, and sweeps every 5 minutes.
- Transcripts appear in adapter logs only at `GLASSES_LOG_LEVEL=debug`.
- OpenValet keeps its own conversation history and memory, under OpenValet's rules.

## Repository layout
```
protocol/   phone ⇄ adapter contract (PROTOCOL.md + JSON Schemas)
adapter/    Glasses Adapter (Python 3.12, asyncio, aiohttp, uv)
android/    Glasses app (Kotlin, Jetpack Compose, Meta Wearables DAT SDK)
scripts/    setup / build / install / run helpers (lib/env.sh is shared)
docs/       architecture.html and the design plan
dist/       built APKs (git-ignored)
```
`CLAUDE.md` has the folder and engineering rules.

---

This project is not affiliated with or endorsed by Meta or EssilorLuxottica. Ray-Ban and Meta are trademarks of their respective owners.
