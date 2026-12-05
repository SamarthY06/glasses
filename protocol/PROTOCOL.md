# Glasses wire protocol, version 1

The single source of truth for every message between the **Glasses** Android app (the phone) and the **Glasses Adapter** (Mac), and for how the adapter maps them onto **OpenValet**'s agentd API.
- The JSON Schemas in `protocol/schemas/` are the machine-readable form of sections 3 to 5 and 10. Each schema has an `examples` array; both test suites use them as fixtures. If this document and a schema disagree, fix both in the same change (CLAUDE.md, "Protocol first").
- Section 9 (adapter ⇄ agentd) describes OpenValet's existing API as Glasses uses it. Glasses does not define or change it; the source is `docs/plan/OPENVALET-INTEGRATION.md` (agentd API 1.3).
- History: an earlier draft of this protocol targeted a Claude Code MCP relay. That design was replaced before any code was written, so this is still `protocol: 1`.

---

## 1. Shape of one turn

```
Phone   press ─┬─ capture frame ─ encode ─ PUT /v1/frames/T ─────────────▶ adapter writes <frames>/T.jpg (atomic)
               └─ STT ......................... final text
                                     └─ ws ask{T, has_frame} ─▶ ack (same step)
Adapter                                 agentd ask{turn n, text + photo path note} ─▶ status started
OpenValet (agent loop)                  text deltas ─▶ adapter sentence segmenter ─▶ speak{T, 0, "…"} ─▶ phone TTS starts
                                        tool_start{Read, narration} ─▶ status tool (+ speak narration, rate-limited)
                                        confirm{q} ─▶ confirm{T, q, prompt} ─▶ phone speaks, listens ─▶ answer{T, q, "yes"} ─▶ agentd confirm
                                        text … ─▶ speak{T, 1..}
                                        done ─▶ reply{T, full text, chunks} (terminal)
```

Rules that keep the turn fast:
1. **Nothing waits if it could have run earlier.** The frame is captured and uploaded while the user is still talking. `ask` is sent the moment the transcript is final and never waits for capture or upload. The adapter sends the ask to OpenValet at once and names the frame by its deterministic path (`<frames>/<turn_id>.jpg`); the agent opens it seconds later, by which time the upload has landed (section 9.3).
2. **First audible output as soon as possible.** The adapter turns OpenValet's streamed text into complete sentences and sends each one as `speak` the moment it ends. The phone speaks them in order while later sentences are still being generated. There is no "wait for the whole answer".
3. **One frame per question**, keyed by `turn_id`. No video.
4. **Every wait has a limit** (section 7), and every silent failure has a signal: `backend_state`, `status slow`, `E_BACKEND_*`, `E_TIMEOUT`.
5. **Idempotent by `turn_id`, resumable by `seq`.** Retries never send a question to OpenValet twice, and a Wi-Fi drop never loses spoken output or the reply.

---

## 2. Transport

| Item | Value |
|---|---|
| Adapter address | `0.0.0.0:7717` (`GLASSES_PORT`). The phone uses `ws://<mac-ip>:7717` and `http://<mac-ip>:7717`. |
| Control channel | One WebSocket per phone at `GET /v1/ws`. UTF-8 JSON text frames, one message per frame. **No binary frames** (a binary frame closes 1003). |
| Images | `PUT /v1/frames/{turn_id}`, raw `image/jpeg` body, sent in parallel with the WebSocket. |
| Audio | None. The phone speaks with its own TTS in v1. |
| Auth | `Authorization: Bearer <token>` on the upgrade and on every route except `GET /health`. Never in a query string, cookie or log. A bad or missing token gets HTTP `401` before the upgrade. |
| Browser guard | Any request carrying an `Origin` header gets `403 E_FORBIDDEN`. OkHttp sends no `Origin`. |
| Keepalive | Phone: OkHttp `pingInterval(15 s)`. Adapter: aiohttp `heartbeat=20` and a 45 s receive timeout. App-level `ping`/`pong` is only for showing RTT. |
| Compression | Off. |

### 2.1 Envelope rules
- Every message is a JSON object with a string `type`.
- Every adapter→phone message has `seq`. `welcome` and `pong` always use `seq: 0` and are never replayed. All other messages use a per-device counter that starts at 1 for each adapter `session_id`, goes up by exactly 1, and is stored for replay (section 8).
- Phone→adapter messages have no `seq`.
- **Unknown fields are ignored** on both sides.
- **Adapter classification order** for a phone message (first match wins): (1) not valid JSON, or not an object with a string `type` → `E_BAD_REQUEST`; (2) `type` not one of `hello`/`ask`/`cancel`/`answer`/`reset`/`ping` → `E_UNKNOWN_TYPE`; (3) `ask` whose `text` is a string longer than `max_ask_text_chars` → `E_TOO_LARGE` (with `turn_id` if valid); (4) full schema check → `E_BAD_REQUEST` (with `turn_id` if one could be read; the turn is then over).
- **The phone ignores** adapter messages with an unknown `type` (logged, not an error), treats unknown `status.state`, `backend.state`, `confirm_closed.outcome` and `agent_kind` values as informational, and treats an unknown `error.code` as terminal for its turn.
- Ids match `^[A-Za-z0-9_-]{8,64}$`, so they are safe as file names. The phone creates `turn_id` (`UUID.randomUUID()`) and `device_id` (a UUID created once at install). The adapter creates `session_id` (UUIDv7). `question_id` is OpenValet's, passed through unchanged (`^[A-Za-z0-9_.:-]{1,128}$`).
- Field names are `snake_case`.

---

## 3. Phone → adapter (WebSocket)

### 3.1 `hello` (`hello.schema.json`)
Must be the first message, within 5 s of the upgrade.
```json
{ "type": "hello", "protocol": 1, "device_id": "6f1c2a8e-3b7d-4c51-9a0e-2d4f8b6c1e90",
  "device_name": "Galaxy M13", "app_version": "0.1.0",
  "resume": { "session_id": "01938a2e-5a10-7c22-8e3f-1b2c3d4e5f60", "last_seq": 41 } }
```
- Leave out `resume` on the first connect of the app process. On every reconnect send the `session_id` from the last `welcome` and the highest `seq` handled.
- If another socket is already open with the same `device_id`, the adapter closes the old one with `4409`.

### 3.2 `ask` (`ask.schema.json`)
```json
{ "type": "ask", "turn_id": "f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d", "text": "What am I looking at?",
  "has_frame": true, "frame_captured_at": 1764950401250, "lang": "en-US", "stt_confidence": 0.91 }
```
- `has_frame: true` means the phone selected a frame source and started capture for this turn; the `PUT /v1/frames/{turn_id}` follows or is already done. The phone never waits for capture or upload before sending `ask`.
- Text-only asks (`has_frame: false`) are valid. An empty transcript is never sent (the phone plays an error earcon).
- The adapter answers with `ack` in the same step, **unless the ask is rejected** (`E_BAD_REQUEST`, `E_TOO_LARGE`, `E_RATE_LIMITED`, `E_BACKEND_OFFLINE`, `E_BACKEND_AUTH`, `E_BACKEND_INCOMPATIBLE`): then the turn-scoped `error` replaces the `ack` and satisfies the phone's ack wait.
- If the `turn_id` is already known: `ack{duplicate: true}` and nothing is sent to OpenValet. If that turn already ended, its terminal message (`reply`, or `error` with this `turn_id`) is sent again with a new `seq`.
- **One active turn adapter-wide.** A new ask while another Glasses turn is active supersedes it: the old turn gets `error E_CANCELLED` ("superseded") and the adapter interrupts it in OpenValet before asking (section 9.4). Barge-in therefore needs no special case.

### 3.3 `cancel` (`cancel.schema.json`)
```json
{ "type": "cancel", "turn_id": "f3b2c1d0-5e6f-4a7b-8c9d-0e1f2a3b4c5d" }
```
The adapter sends `error E_CANCELLED` (terminal) at once, then stops the OpenValet turn (section 9.5). Later events for that turn are dropped. Cancelling an unknown or finished turn does nothing.

### 3.4 `answer` (`answer.schema.json`)
The user's answer to an open `confirm` (section 4.5).
```json
{ "type": "answer", "turn_id": "f3b2c1d0-…", "question_id": "q_ab12", "text": "yes go ahead" }
{ "type": "answer", "turn_id": "f3b2c1d0-…", "question_id": "q_ab12", "approved": false }
```
- `text` is the raw transcript. The adapter classifies it (section 9.6) as **yes**, **no**, **change** (a longer reply that is not a plain yes, e.g. "no, send it to Priya") or **stop** ("stop", "cancel", "never mind").
- `approved` is an explicit on-screen Yes/No tap and wins over `text`.
- An answer for a question that is no longer open gets `confirm_closed{outcome: "expired"}` (never an error, never applied).

### 3.5 `reset` (`reset.schema.json`)
```json
{ "type": "reset" }
{ "type": "reset", "hard": true }
```
Starts a fresh OpenValet voice session next time (Settings → "Start a new conversation"). `hard` also stops a running turn. No reply on success. On failure (backend not online) the adapter sends a connection-level `error` without `turn_id`.

### 3.6 `ping` (`ping.schema.json`)
```json
{ "type": "ping", "nonce": 17 }
```

---

## 4. Adapter → phone (WebSocket)

### 4.1 `welcome` (`welcome.schema.json`)
```json
{ "type": "welcome", "seq": 0, "protocol": 1, "session_id": "01938a2e-5a10-7c22-8e3f-1b2c3d4e5f60",
  "adapter_version": "0.1.0", "resume": "replayed", "replayed": 2,
  "backend": { "state": "online", "api": "1.3" },
  "limits": { "max_ws_message_bytes": 65536, "max_frame_bytes": 2097152, "max_ask_text_chars": 2000,
              "soft_timeout_ms": 15000, "turn_timeout_ms": 300000, "confirm_window_ms": 10000 } }
```
`resume`:
- `none`: `hello` had no `resume`.
- `replayed`: the session matched and every `seq > last_seq` was still buffered. Exactly `replayed` messages follow, with their original `seq`.
- `reset`: the adapter restarted (new `session_id`) or the buffer moved past `last_seq`. The phone sets its seq counter back to 0 and **resends every ask that has no terminal message yet**, re-PUTting the exact JPEG bytes it kept for each `has_frame` turn, in parallel with the ask. Idempotency makes this safe.

`backend` is the adapter's link to OpenValet (section 4.9).

### 4.2 `ack` (`ack.schema.json`)
```json
{ "type": "ack", "seq": 2, "turn_id": "f3b2c1d0-…", "duplicate": false }
```

### 4.3 `status` (`status.schema.json`)
```json
{ "type": "status", "seq": 3, "turn_id": "f3b2c1d0-…", "state": "started" }
{ "type": "status", "seq": 5, "turn_id": "f3b2c1d0-…", "state": "tool", "tool": "Read", "text": "Looking at the photo" }
```
| state | Meaning | Phone |
|---|---|---|
| `started` | OpenValet accepted the ask (`turn_uid` returned) | shows "Thinking" |
| `tool` | The agent started a tool. `tool` = name, `text` = OpenValet's narration if any | shows it |
| `waiting_desktop` | The agent waits for the Mac's shared desktop lock (`status{waiting_for:"desktop"}`) | shows it |
| `slow` | No OpenValet event for `soft_timeout_ms` (paused while a confirm is open). At most once per turn | speaks "Still working on it" once |

`status` is informational and never ends a turn. Spoken progress arrives as `speak`.

### 4.4 `speak` (`speak.schema.json`)
```json
{ "type": "speak", "seq": 6, "turn_id": "f3b2c1d0-…", "index": 0, "text": "That's a bottle of olive oil.", "source": "answer" }
```
- One or more complete, speakable sentences (markdown, code and URLs already removed). `index` starts at 0 per turn and grows by 1 across all sources.
- `source`: `answer` (sentences of the streamed answer), `say` (an interim line the agent chose to speak), `narration` (a tool narration; the adapter sends one only if nothing was spoken for this turn in the last 3 s, at most one per 6 s).
- **Phone rule:** append to the turn's speech queue and speak in `index` order with local TTS, starting immediately. Drop it if the turn is not current. While a confirm is open (prompt spoken, answer being heard), the queue is paused and new chunks wait.

### 4.5 `confirm` (`confirm.schema.json`)
OpenValet's safety gate asks before an outward action (send a message, delete, buy…).
```json
{ "type": "confirm", "seq": 8, "turn_id": "f3b2c1d0-…", "question_id": "q_ab12",
  "prompt": "Send the email to Bob saying you'll be ten minutes late?", "summary": "Send email",
  "target": "bob@example.com", "expires_in_ms": 9800 }
```
**Phone rule (must fit OpenValet's 10 s voice window):**
```
on confirm:
  stop the chunk being spoken (it goes back to the head of the queue), pause the queue, speak prompt, earcon(LISTEN)
  listen with phone STT, no button press needed, until final or (expires_in_ms − 1500 ms) after receipt
  final text non-empty → answer{text}         screen Yes/No tap at any time → answer{approved}
  nothing heard        → answer{approved:false} and speak "Okay, I won't."
  INTERRUPT trigger    → cancel{turn_id}
on confirm_closed for it → stop listening; resume the speech queue
```

### 4.6 `confirm_closed` (`confirm_closed.schema.json`)
```json
{ "type": "confirm_closed", "seq": 10, "turn_id": "f3b2c1d0-…", "question_id": "q_ab12", "outcome": "approved" }
```
Outcomes pass through OpenValet's `question_closed` (`approved`, `denied`, `changed`, `answered`, `expired`, `skipped`) plus `cancelled`. On `expired` the phone speaks "I didn't hear a yes, so I didn't do it." Not terminal: the turn continues and ends with `reply` or `error`.

### 4.7 `reply` (`reply.schema.json`). Ends the turn.
```json
{ "type": "reply", "seq": 11, "turn_id": "f3b2c1d0-…",
  "text": "That's a bottle of olive oil. The label says extra virgin, from Crete.",
  "chunks": 3, "interrupted": false, "duration_ms": 4810 }
```
- `text` is the whole answer for the screen (step lines before tools are excluded, as OpenValet does).
- `chunks` = number of `speak` messages sent for this turn. The turn is finished on the phone once chunks `0..chunks-1` have been spoken (or skipped). If `chunks` is 0 and `text` is not empty, the phone speaks `text`.
- `interrupted: true` = OpenValet stopped the turn early for a reason that was not this phone's cancel (for example another voice owner took over). The phone plays the error earcon.

### 4.8 `error` (`error.schema.json`)
```json
{ "type": "error", "seq": 9, "turn_id": "f3b2c1d0-…", "code": "E_AGENT", "message": "rate limited",
  "retryable": true, "agent_kind": "rate_limit" }
```
With `turn_id` it ends that turn; without it, it is connection-level and non-fatal. Codes in section 6.

### 4.9 `backend_state` (`backend_state.schema.json`)
```json
{ "type": "backend_state", "seq": 12, "backend": { "state": "offline", "detail": "OpenValet is not running on this Mac" } }
```
Sent to every device when the adapter's agentd link changes state. `state`:

| state | Cause (section 9.7) | Asks |
|---|---|---|
| `connecting` | first connect or reconnect in progress | waited for up to 2 s, then rejected with the code of the state reached |
| `online` | `hello` + `subscribe` done | accepted |
| `offline` | `agent.sock` missing or refusing: OpenValet's services are not running | `E_BACKEND_OFFLINE` |
| `unauthorized` | voice token file missing, or agentd answered `unauthorized` | `E_BACKEND_AUTH` |
| `incompatible` | agentd answered `version_mismatch` (API is not the pinned 1.3) | `E_BACKEND_INCOMPATIBLE` |

### 4.10 `pong` (`pong.schema.json`)
```json
{ "type": "pong", "seq": 0, "nonce": 17 }
```

---

## 5. HTTP routes

All routes except `/health` need the bearer token. Every non-2xx body follows `http_error.schema.json`: `{"error": "<code>", "message": "..."}`.

| Method & path | Auth | Request | Success | Errors |
|---|---|---|---|---|
| `GET /health` | none | — | `200` `http_health_response` | — |
| `GET /v1/ws` | bearer | WebSocket upgrade | `101` | `401`, `403` (Origin), `429` (lockout or too many devices) |
| `PUT /v1/frames/{turn_id}` | bearer | `Content-Type: image/jpeg`, `Content-Length` required, raw JPEG body (starts with `FF D8 FF`) | `201` `http_frame_put_response`; `200` if identical bytes are already stored | `400` bad id or not a JPEG, `409 E_ID_CONFLICT` (different bytes for this id), `411 E_LENGTH_REQUIRED`, `413 E_TOO_LARGE` (both decided from `Content-Length` before reading the body), `415`, `429` |
| `GET /v1/status` | bearer | — | `200` JSON debug snapshot (devices, backend link, open turns, frames dir usage). **Not a contract**, no schema | `401` |

### 5.1 Frame upload
- Body at most `max_frame_bytes` (2 MiB). Recommended: long edge ≤ 1280 px, JPEG quality 80 (60 to 180 KB).
- The adapter writes the bytes atomically (temp file + rename) to `<frames>/<turn_id>.jpg` in OpenValet's voice workspace (section 9.3). A frame may arrive before or after its `ask`; the path is the join, so no in-memory pairing is needed.
- The same `turn_id` with the same bytes again is a no-op (`200`), so a retry after reconnect is safe.

### 5.2 Rate limits
Per device (`device_id`): 30 asks/min (`E_RATE_LIMITED`). Per source IP: 60 frame PUTs/min (`429`), and 10 failed auths in 60 s lock that IP out for 60 s (`429`, also on the `/v1/ws` upgrade; the phone retries after 60 s).

---

## 6. Error codes and close codes

### 6.1 WebSocket `error.code`
| code | When | turn ends? | retryable | Phone says |
|---|---|---|---|---|
| `E_BAD_REQUEST` | invalid JSON or schema failure | if `turn_id` set | no | earcon |
| `E_UNKNOWN_TYPE` | unknown `type` | no | no | — (logged) |
| `E_TOO_LARGE` | `ask.text` over the limit | yes | no | earcon |
| `E_RATE_LIMITED` | more than 30 asks/min | yes | yes | earcon |
| `E_BACKEND_OFFLINE` | OpenValet not running (`agent.sock` missing/refused), or it dropped mid-turn and did not come back within 10 s | yes | yes | "OpenValet isn't running on your Mac." |
| `E_BACKEND_AUTH` | voice token missing or rejected | yes | yes | "Glasses can't sign in to OpenValet. Restart OpenValet." |
| `E_BACKEND_INCOMPATIBLE` | agentd API version mismatch | yes | no | "OpenValet was updated. Update the Glasses adapter." |
| `E_BACKEND_BUSY` | agentd `busy` and the running voice turn is not Glasses's (e.g. OpenValet's own voice app in remote mode) | yes | yes | "Your Mac is busy with another voice request." |
| `E_PAUSED` | agentd `paused` | yes | yes | "OpenValet is paused." |
| `E_AGENT` | OpenValet `error` event; `agent_kind` passes its `kind` through | yes | per kind | auth → "Claude isn't signed in on your Mac." · rate_limit → "Claude is rate limited right now." · network → "Your Mac can't reach Claude." · cli_missing → "Claude isn't installed on your Mac." · timeout → "Claude took too long." · other → "Something went wrong on your Mac." |
| `E_INTERRUPTED` | agentd restarted mid-turn (new `boot`, or listed in `hello.interrupted`) | yes | yes | "OpenValet restarted. Please ask again." |
| `E_TIMEOUT` | no `done` within `turn_timeout_ms` (the adapter interrupts the turn) | yes | yes | "Sorry, no answer from your Mac." |
| `E_CANCELLED` | confirms a `cancel`, or the turn was superseded by a newer ask | yes | no | — |
| `E_INTERNAL` | adapter bug, logged with `turn_id` | if `turn_id` set | yes | earcon |

Connection-level (no `turn_id`) errors may also carry `E_BACKEND_*` in answer to `reset`.

### 6.2 WebSocket close codes
| Code | Meaning | Phone action |
|---|---|---|
| 1000 | Normal (the phone stopped the session) | — |
| 1001 | Adapter shutting down | reconnect with backoff |
| 1003 | Binary frame received | bug: show it, keep backing off |
| 1009 | Message over 64 KiB | bug: show it, keep backing off |
| 1013 | Adapter send queue overflowed | reconnect at once with `resume` |
| 4400 | First message was not a valid `hello` | bug: show it, stop retrying |
| 4401 | Token rotated while connected (the adapter watches `~/.glasses/token`) | show "Re-pair with your Mac", stop |
| 4408 | No `hello` within 5 s | reconnect |
| 4409 | Replaced by a newer connection with the same `device_id` | **don't reconnect** |
| 4426 | Unsupported `protocol` | show "Update the app or adapter", stop |

HTTP `401` on the upgrade twice in a row: "Token rejected, re-pair", stop retrying. HTTP `429` on the upgrade: retry after its `Retry-After` (60 s for the auth lockout, 5 s for "too many devices"; 60 s if the header is missing). Only the 60 s case is shown as a lockout.

---

## 7. Timeouts and limits

| Timer / limit | Default | Where | Action |
|---|---|---|---|
| hello timeout | 5 s | adapter | close 4408 |
| ack timeout | 3 s | phone | resend the same `ask` (once per connection) |
| backend wait on ask | 2 s while `connecting` | adapter | reject with the state's error code |
| frame grace | 5 s after `ask` | adapter | if the PUT has not landed, log `frame.missing`; the agent's note tells it to say the photo failed |
| soft timeout | 15 s with no OpenValet event for the turn; paused while a confirm is open | adapter | `status slow`, once |
| turn timeout | 300 s from `ask` (agent loops with tools can be long); paused while a confirm is open | adapter | agentd `interrupt`, then `error E_TIMEOUT` |
| confirm window | 10 s (OpenValet's, fixed) | agentd | question expires → `confirm_closed{expired}`; the action is denied |
| confirm listen | until `expires_in_ms − 1500 ms` | phone | `answer{approved:false}` |
| phone reply timer | `turn_timeout_ms + 5 s` | phone | `cancel`, speak "Sorry, no answer from your Mac" |
| backend drop mid-turn | 10 s to reconnect with the same `boot` | adapter | otherwise `E_BACKEND_OFFLINE` / `E_INTERRUPTED` |
| idle socket | 45 s with no inbound traffic | adapter | close; the phone reconnects |
| WebSocket message | 64 KiB | adapter | close 1009 |
| frame | 2 MiB | adapter | `413` |
| `ask.text` | 1–2000 chars | both | `E_TOO_LARGE` |
| `speak.text` | 1–600 chars | adapter | longer sentences are cut at a clause boundary |
| `reply.text` | ≤ 8000 chars | adapter | truncated at a sentence end |
| devices | 4 connected at once (registered devices plus sockets still in their hello; replaced sockets of a reconnecting device do not count) | adapter | the 5th upgrade gets `429` with `Retry-After: 5` |
| turn records | 15 min or 200 turns (LRU) | adapter | idempotency window |
| replay buffer | 500 messages or 10 min per device | adapter | older positions → `resume: reset` |
| frames on disk | newest 20 kept, and none older than 1 h; swept every 5 min | adapter | — |

Phone reconnect backoff: 0.5, 1, 2, 4, 8, 15, then 30 s (cap), ±20 % jitter, reset after 30 s healthy; immediate reconnect when Android reports the network is back.

---

## 8. Reliability semantics

### 8.1 Turn lifecycle on the adapter
```
received ─ack─▶ submitting ─▶ started ─▶ streaming ─▶ [confirming ⇄ streaming]* ─▶ replied     (terminal)
   │                │              └─▶ cancelled (E_CANCELLED) │ timed_out (E_TIMEOUT) │ failed (E_*)  (terminal)
   └─▶ rejected (error instead of ack)
```

### 8.2 Ordering
- Messages to one device go out in `seq` order over one socket.
- Within a turn, `speak.index` order equals `seq` order. A `confirm` is sent after every `speak` produced before it.
- Ops to agentd go over one connection and run strictly in order (OpenValet guarantees it), so "interrupt old turn, then ask new turn" and the cancel sequence need no extra waiting.

### 8.3 Phone offline mid-turn
The OpenValet turn keeps running (the adapter's agentd connection does not depend on the phone). Every `speak`, `confirm`, `reply` goes into the device's replay buffer. On reconnect `resume` replays them; the phone speaks chunks only for its current turn, and if the turn already has its `reply` it shows the text and speaks it only if it spoke none of the chunks. A `confirm` that expired while the phone was away arrives with its `confirm_closed{expired}` right behind it, so the phone never prompts for it.

### 8.4 Several phones
Each phone is keyed by `device_id`. Turn messages go **only to the phone that asked**. `backend_state` goes to everyone. One shared token in v1.

---

## 9. Adapter ⇄ OpenValet agentd (how Glasses uses the existing API)

Reference: `docs/plan/OPENVALET-INTEGRATION.md`. Nothing here requires an OpenValet change.

### 9.1 Connection
- Unix socket `$MAC_HOME/run/agent.sock` (`MAC_HOME` defaults to `~/.mac-agent`; `GLASSES_AGENT_SOCKET` overrides). NDJSON, one JSON object per line, ≤ 1 MiB per line. Same macOS user as OpenValet.
- **One persistent connection** per adapter process, independent of the phone (agentd interrupts a voice turn 3 s after its last voice connection closes).
- Token: read `$MAC_HOME/run/voice-token` at **every** connect attempt (macsvc rotates it on restart); fallback `$MAC_HOME/run/dev-tokens.json` key `voice`; override `GLASSES_AGENT_TOKEN_FILE`. Never logged.
- Handshake, in order: `hello{api:"1.3", token, client:"glasses-adapter/<version>", client_epoch:<random 32 hex per process, reused on reconnect>, conversations:["voice:local"]}` → `subscribe{conv:"voice:local", after?:{boot,seq}}` → `status{conv:"voice:local"}`. If `status.running.uid` contains `:<own epoch>:` and its turn is not an open Glasses turn (an `ask` whose reply was lost), `interrupt{turn}` before going online.
- First run against each agentd (flag `fresh_session_done.<resolved socket path>` in `~/.glasses/state.json`, so a dev agentd never marks the live one done): `warm{conv}` then `reset{conv, hard:false}`, so Glasses does not share OpenValet's local voice app session file (integration note §12.2).
- Reconnect backoff 0.2, 0.5, 1, 2, 4, 8, 10 s. `version_mismatch`: retry every 60 s only. `unauthorized`: re-read the token file, keep backing off.
- Never sent: `voice_settings`, `set_name`, `set_language`, `stop_other`, `sleep`, `handoff`.

### 9.2 Ask mapping
| Phone | agentd |
|---|---|
| `ask{turn_id T, text, has_frame}` | `ask{conv:"voice:local", turn:n, text: note(text, path?), attachments?}` with `n` a per-process counter starting at 1. Reply `{turn_uid}` → `status started` |

### 9.3 The frame
- Path: `<frames>/<turn_id>.jpg`, `<frames>` = `$MAC_HOME/workspace/glasses/frames` (`GLASSES_FRAMES_DIR` overrides). It is inside the voice brain's working directory, so the agent's `Read` needs no escalation and OpenValet's safety gate allows it.
- agentd accepts `ask.attachments` but does not use them yet, so the path goes **in the text**. `attachments:[{path, kind:"image", name:"glasses.jpg"}]` is added only when the file already exists at ask time (harmless now, useful if OpenValet starts honouring it).
- Note appended to the transcript (built by `core/prompt.py`, snapshot-tested):
  - with frame: `\n\n[Glasses: the user is talking through camera glasses and hears you through the glasses speakers. Their view when they asked is the photo at <path>. If the question is about what they see, open it with Read first. If the file is not there yet, try once more a moment later; if it is still missing, say the photo did not come through.]`
  - without: `\n\n[Glasses: the user is talking through camera glasses and hears you through the glasses speakers. There is no photo for this question.]`

### 9.4 Events → phone
| agentd event (for our `turn`) | Adapter action |
|---|---|
| `text` | append to the turn's segmenter; every completed sentence → `speak{source:"answer"}`; also append to the answer buffer |
| `text{text:"", tool_follows:true}` | clear the answer buffer (what was spoken stays spoken: it worked as a progress line) |
| `say` | flush the segmenter, then `speak{source:"say"}` |
| `tool_start` | `status{tool, text: narration}`; narration → `speak{source:"narration"}` under the rate rule in 4.4 |
| `tool_end` | nothing |
| `confirm` | flush the segmenter, then `confirm{question_id, prompt: question ?? summary + ", shall I go ahead?", summary, target, expires_in_ms: 10000 − (now − received)}`; pause soft/turn timers |
| `question_closed` for the open question | `confirm_closed{outcome}`; resume timers |
| `status{waiting_for:"desktop"}` | `status waiting_desktop` |
| `done` | flush the segmenter, then `reply{text: buffer.strip(), chunks, interrupted: data.interrupted && not cancelled by us, duration_ms}` |
| `error` | `error E_AGENT{agent_kind: kind, message}` (kind `paused` → `E_PAUSED`). No `done` follows |
| `interrupted` / new `boot` on reconnect | `error E_INTERRUPTED` |
| `attach`, other `status` keys, `question` | ignored in v1 (logged at debug) |

Ask responses: `busy` → if the running voice turn is the adapter's own, `interrupt` it and retry the ask once; otherwise `E_BACKEND_BUSY`. `paused` → `E_PAUSED`. `bad_args` → `E_INTERNAL`. No reply in time, or the link dropped while waiting (the ask may still have started turn n): the phone gets `E_BACKEND_OFFLINE`, the adapter keeps turn n marked as possibly running and sends `interrupt{n}`; `stopped:false`, `done`/`error` or the reconnect orphan check clears it, so the next ask is not stuck on `busy`.

### 9.5 Cancel and supersede
- No confirm open: `interrupt{conv, turn:n}`.
- Confirm open: `confirm{question_id, approved:false}` → `revoke_all{conv}` → `interrupt{conv, turn:n}`, written back to back on the one connection (ordered by agentd, so no approval window remains).
- The phone already got `E_CANCELLED`; the adapter waits for that turn's `done` only internally, and drops its events.

### 9.6 Answer mapping
| Classification of `answer` | agentd ops |
|---|---|
| `approved: true` or text = yes | `confirm{question_id, approved:true}` |
| `approved: false` or text = no | `confirm{question_id, approved:false}` |
| text = change | `confirm{approved:false}` then `steer{conv, turn:n, text}` (the agent hears the correction) |
| text = stop | the cancel sequence (9.5) and `error E_CANCELLED` to the phone |
| `stale_question` response | `confirm_closed{outcome:"expired"}` |

Classifier (`core/confirm.py`, Glasses's own word lists, English in v1): normalise (lowercase, strip punctuation); **stop** if it contains a stop phrase ("stop", "cancel", "never mind", "forget it"); **yes** if it contains an affirmative ("yes", "yeah", "yep", "sure", "okay", "ok", "go ahead", "do it", "send it", "confirm", "please do") and no negation ("no", "not", "don't", "nope", "wait"); otherwise **no** if it has three words or fewer, else **change**.

### 9.7 Backend states
| Observation | `backend.state` |
|---|---|
| connecting / backing off after a drop (first 10 s) | `connecting` |
| `ENOENT` / `ECONNREFUSED` on the socket | `offline` |
| no token file, or `unauthorized` | `unauthorized` |
| `version_mismatch` | `incompatible` (`detail` names both versions if agentd reports them) |
| hello + subscribe ok | `online` |

Resume after a drop: same `boot` → `subscribe{after:{boot, seq}}` replays missed events into the open turn. `gap` or new `boot` → `status`, fresh `subscribe`, and the open turn ends with `E_INTERRUPTED`.

---

## 10. Pairing (`pairing.schema.json`)

```
glasses://pair?v=1&hosts=192.168.1.20,10.0.0.5&port=7717&token=Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o&name=nks-mbp
```
- `hosts`: every non-internal IPv4 address of the Mac, `en0` first. The phone probes all of them **in parallel** with `GET /health` (1 s timeout), keeps the first that answers, and probes again after repeated connection failures.
- `token`: 32 random bytes, base64url, 43 characters. Stored in `~/.glasses/token` (0600, dir 0700) on the Mac and encrypted with an AndroidKeyStore key on the phone. This token protects the LAN side only; it is unrelated to OpenValet's tokens.
- Delivery in v1:
  1. `scripts/install-apk.sh --pair` sends the URI over USB as an explicit-component intent extra, quoted for the device shell: `adb shell "am start -n dev.openvalet.glasses/.MainActivity -a dev.openvalet.glasses.PAIR --es pair_uri '$URI'"` (base64url never contains `'`).
  2. Manual entry in the app (host, port, token).
  3. `cd adapter && uv run glasses-adapter pair` prints the URI and fields. QR codes are phase 2.
- `glasses://pair` is **not** accepted from a browsable VIEW intent. The `glasses` scheme's BROWSABLE filter serves only the Meta DAT registration callback. Pairing arrives only through the explicit `dev.openvalet.glasses.PAIR` action or manual entry, and the app always shows a confirmation screen (Mac name and hosts) before saving.

---

## 11. Versioning
`protocol: 1` is negotiated in `hello`/`welcome`. Adding an optional field, a new message `type`, a new `status.state`, `backend.state`, `speak.source`, confirm outcome or error code keeps the version (unknowns are ignored or treated as described in 2.1). Removing or renaming a field, or changing what it means, requires `protocol: 2`.

The adapter pins agentd API `1.3` (`GLASSES_AGENT_API`). A new OpenValet API is handled by updating the adapter's `agent/protocol.py`, never by changing this protocol unless the phone-visible behaviour changes.
