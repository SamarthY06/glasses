# OpenValet backend: integration map for the Glasses Adapter

Status: research, 2026-12-05. Read-only survey of `~/OpenValet` (nothing there was changed).
All paths below are relative to `~/OpenValet/` unless they start with `~`.
`D/` = `daemon/src/`, `T/` = `daemon/tests/`.

Bottom line: **Glasses can be a pure adapter with zero OpenValet changes.** It connects to agentd's
unix socket as a **`voice` client** using the token macsvc already writes to
`~/.mac-agent/run/voice-token`, drives conversation `voice:local`, and passes the glasses frame as a
**file path inside the ask text**. agentd accepts `ask.attachments` but currently drops them.
Section 12 lists the caveats and one optional patch.

---

## 1. Process topology (who runs what)

| Process | Started by | Lifetime | Evidence |
|---|---|---|---|
| `macsvc` (supervisor) | launchd LaunchAgent `~/Library/LaunchAgents/com.mac-agent.services.plist` (`RunAtLoad`, `KeepAlive`) | always on, independent of the app | plist; `D/macsvc/__main__.py:1-22` |
| `agentd` (brain API) | macsvc child, token JSON on stdin (the "lifeline") | restarts with backoff; exit 2 = bad tokens, no restart | `D/macsvc/__main__.py:240-250` |
| `chatd` (WhatsApp) | macsvc child, `{"token": <chat>}` on stdin | same | `D/macsvc/__main__.py:244-249` |
| `macd` (local voice: mic, wake word, TTS) | **OpenValet.app** (`Supervisor.swift`, `python -m macd --audio swift`) | only while the app runs | `app/Sources/MacApp/Supervisor.swift:1-15,72` |
| OpenValet.app | user / login item | — | `~/Applications/OpenValet.app` (binary `Contents/MacOS/Mac`) |

Notes from the live machine (2026-12-05):
- macsvc runs `daemon/.venv/bin/python -m macsvc` with `PYTHONPATH=~/.mac-agent/release/<sha>/daemon/src`,
  so **agentd runs a release snapshot, not the working tree**. Today `agentd/` in that snapshot
  matches the working tree (API 1.3). `macd` from the app uses the working tree
  (`defaults read io.github.macagent.Mac daemonDir`).
- `~/.mac-agent/config.toml` `[brain] mode = "local"`: macd runs its **own** in-process Claude brain
  and does **not** hold agentd's `voice:local`. It opens only short side connections with the voice token
  for `stop_other` and task ops (`D/macd/brain/remote.py:194-230`).
- No `voice:local` record exists yet in `~/.mac-agent/agent/state/conversations.json`. Only WhatsApp
  conversations exist. See §12.2 (first-hello migration).

Doc note: the code cites `docs/agentd-api.md` as the source text (`D/agentd/schema.py:1-14`). That file
lives in a private repo (`TasksClient.swift:8` says `Mac-private/docs/agentd-api.md`) and is not on disk.
`D/agentd/schema.py` plus `T/agentd/test_api_contract.py` are the contract used here.

## 2. Socket: path, permissions, framing

- Path: `~/.mac-agent/run/agent.sock`. Code: `AgentPaths.sock` at `D/agentd/service.py:112-114`, `HOME`/`RUN_DIR`
  at `D/macd/config.py:15-16` (`MAC_HOME` env overrides `~/.mac-agent`). `agentd --socket` overrides it
  (`D/agentd/__main__.py:136`).
- Permissions: dir 0700, socket 0600, umask 077 at bind (`D/macd/unixsock.py:24-41`). Peer uid is
  checked with `getpeereid`, and another uid is closed with no reply (`D/agentd/server.py:169-175`). **The adapter must run
  as the same macOS user.** Live: `srw------- nks ~/.mac-agent/run/agent.sock`.
- Framing: NDJSON, UTF-8, one JSON object per line, **max 1 MiB per line** (`MAX_LINE_BYTES`,
  `D/agentd/schema.py:28`). A longer line or bad JSON gets `bad_frame` and the connection closes
  (`D/agentd/server.py:197-210`). Unknown fields are ignored and `null` optional fields are omitted
  (`D/agentd/schema.py:7-11`).
- Requests: `{"id": <int>, "op": "<name>", ...fields}`. Responses: `{"id", "ok": true, "data": {...}}` or
  `{"id", "ok": false, "code", "error", "data"?}` (`D/agentd/schema.py:1154-1178`). Events have `"ev"`
  and no `id` (`D/agentd/schema.py:1196-1209`).
- Ops on one connection run **strictly in order**. `ask` replies at once (it does not wait for the answer)
  (`D/agentd/server.py:5-6`). Responses come back in request order (`T/agentd/test_api_contract.py:295`).
- Back-pressure: more than 10,000 queued events gets `slow_client` and the connection closes. Resume with `subscribe.after`
  (`D/agentd/schema.py:30`, `D/agentd/server.py:61-71`).
- Replay buffer: the last 2,000 events per conversation (`D/agentd/schema.py:29`, `D/agentd/stream.py:27-62`).

## 3. hello handshake

The first line **must** be `hello`, or the server answers `hello_required` and closes (`D/agentd/server.py:213-215`).

```json
{"id":1,"op":"hello","api":"1.3","token":"<64 hex>","client":"glasses-adapter/0.1","client_epoch":"<random 32 hex>","conversations":["voice:local"]}
```
Fields (`D/agentd/schema.py:320-327`). Rules (`D/agentd/server.py:239-278`):
- `api` must equal `API_VERSION` = **"1.3"** (`D/agentd/schema.py:27`). Otherwise the server answers `version_mismatch` and closes.
  Pin the version in config and fail loudly on mismatch, because macd and OpenValet.app update together and Glasses does not.
- `token` → kind, looked up server-side. **Identity comes only from the token, never the payload.** An unknown token or
  `test` gets `unauthorized` and the connection closes (`D/agentd/server.py:246-248`, `T/agentd/test_api_contract.py:75-94`).
- `client_epoch` must be non-empty. Use one random value per adapter process and reuse it on reconnect
  (`D/macd/brain/remote.py:9-11`). Turn identity is `turn_uid = "<boot>:<conv>:<epoch>:<turn>"`
  (`D/agentd/schema.py:1029-1030`).
- `conversations`: voice may list only `"voice:local"`. App must list none. Chat must list profile convs.
  An empty list from voice is a "side connection" that cannot ask (`D/agentd/server.py:252-275`).
- `client` is free text and only logged.

Reply:
```json
{"id":1,"ok":true,"data":{"api":"1.3","server":"agentd/…","kind":"voice","boot":"9f2c…","conversations":["voice:local"],"interrupted":[]}}
```
(`HelloData`, `D/agentd/schema.py:661-668`.) `boot` changes on every agentd start (`D/agentd/service.py:930`,
`os.urandom(8).hex()`). `interrupted` lists turns cut by an agentd restart (`D/agentd/service.py:977-1001`).

## 4. Client kinds and permissions

`KIND_OPS` at `D/agentd/schema.py:1000-1014`, enforced at `D/agentd/server.py:289-296`:

| kind | ops | conversations | can `ask`? |
|---|---|---|---|
| `voice` | ask, steer, interrupt, confirm, revoke_all, reset, warm, sleep, handoff, set_context, set_language, set_name, voice_settings, connect_check, status, subscribe, stop_other, task_* | only `voice:local` | **yes** |
| `chat` | ask, steer, interrupt, reply, question_posted, new_session, reset, set_context, status, subscribe, ack, pause, ws_list, profile_list, profile_command | `<channel>:<chat_id>` with an enabled profile, checked live on every op (`D/agentd/service.py:1066-1076`) | yes, but only for profiled chats |
| `app` | status, cancel, pause, ws_*, profile_*, task_* | none (may address any existing conv) | **no** |
| `test` | all | — | rejected by the real agentd |

Voice specifics: `steer` and `interrupt` need `turn` (`D/agentd/schema.py:1025-1026`). `reply` is chat-only, so voice answers
confirmations with the explicit `confirm` op (§8). `tool_start.narration` is sent only on voice (`D/agentd/service.py:419-424`).

## 5. Getting a token

| Mode | Where the token comes from | Kinds available to a third process | Evidence |
|---|---|---|---|
| **Production (macsvc)** | macsvc mints 3 random 64-hex tokens **per macsvc boot** and gives `{"tokens":{chat:"chat",app:"app",voice:"voice"}}` to agentd's stdin. It writes **`~/.mac-agent/run/app-token`** and **`~/.mac-agent/run/voice-token`** (0600, 0700 dir, atomic). Both are deleted at stop. **The chat token is never on disk.** | `voice`, `app` | `D/macsvc/__main__.py:5-11,273-300` |
| Agentd child restart | same tokens reused (lifeline line rewritten) | — | `D/macsvc/__main__.py:184-186` |
| macd | lifeline `{"token"}` from the app, else `run/voice-token`, else `dev-tokens.json` | voice | `D/macd/brain/remote.py:69-90` |
| OpenValet.app | reads `run/app-token`; retries with 1→30 s backoff when it is absent | app | `app/Sources/MacApp/TasksClient.swift:8-10,332-350` |
| **Dev** | `python -m agentd --dev` makes one token per kind and writes `~/.mac-agent/run/dev-tokens.json` = `{"app":…,"chat":…,"voice":…}` (0600). No lifeline, and it warns at every start. | all three | `D/agentd/__main__.py:49-58,148-149` |
| Lifeline parse | tokens must be ≥32 chars, kinds voice/chat/app only | — | `D/agentd/__main__.py:35-46` |

Dev caveat: agentd holds an exclusive `flock` on `~/.mac-agent/run/agent.pid.lock` (`D/agentd/__main__.py:61-71,143-146`),
so `agentd --dev` **cannot run while macsvc's agentd runs**. For dev, either stop the LaunchAgent, or run a second
instance with a different `MAC_HOME` (and `--socket`) plus `--fake-brain` for tests without Claude
(`D/agentd/__main__.py:137`).

Adapter rule: read `voice-token` at each connect attempt, not once. macsvc restarts change it, and an `unauthorized`
reply means "re-read the file and retry with backoff", not "fatal". Never log it. The `run/` dir is denied to every tool in the
agent's own gate (`MAC_PRIVATE`, `D/macd/brain/gate.py:139-141`).

## 6. ask: text + image

Shape (`D/agentd/schema.py:135-146,331-339`):
```json
{"id":2,"op":"ask","conv":"voice:local","turn":1,"text":"What am I looking at?",
 "attachments":[{"path":"~/.mac-agent/workspace/glasses/frames/1733400000-1.jpg","kind":"image","name":"glasses.jpg"}]}
```
- `turn`: an int, unique per `(boot, conv, epoch)`. Reuse gets `bad_args` "That turn number was already used."
  (`D/agentd/service.py:1431-1437`). Use a monotonic counter per adapter process.
- `attachments[].kind` ∈ `"image" | "document"` (Literal). Anything else gets `bad_args` (`T/agentd/test_schema.py:445`).
  It is a **path**, never bytes. No base64 field exists, and the 1 MiB line cap rules out inline images anyway.
- `meta` (`replayed`, `sent_at`, `msg_ref`) is optional. `context` is chat-only, and voice gets `bad_args`
  (`D/agentd/service.py:1458-1460`).
- Reply: `{"ok":true,"data":{"turn_uid":"<boot>:voice:local:<epoch>:1"}}` (`D/agentd/schema.py:671-673`).
- Errors: `busy` (a turn is already running and not stopping), `paused`, `bad_args`
  (`D/agentd/service.py:1446-1469`).

**FINDING: agentd ignores `attachments`.** `Service.ask` (`D/agentd/service.py:1446-1469`) never reads
`op.attachments`. The brain API is text-only (`Brain.ask(turn_id, text)`, `D/macd/contracts.py:176`;
`ClaudeBrain.ask`, `D/macd/brain/claude_brain.py:486-496`). A grep across `agentd/` finds the field only in
the schema. chatd sends WhatsApp files the same way with `text="(see the file)"` (`D/chatd/runner.py:1011-1016`), so
this is an existing OpenValet gap that affects WhatsApp too. Size limits and accepted formats are therefore **not enforced by agentd at all**.

**Zero-change workaround (recommended):** the adapter writes the JPEG to disk and names the path in the
text, so the agent's `Read` tool loads it as an image:
```
text = "<transcript>\n\n[Glasses: the user is wearing camera glasses. Their current view is the photo at
~/.mac-agent/workspace/glasses/frames/1733400000-1.jpg. Open it with Read before answering if the
question is about what they see.]"
```
Also send it in `attachments`. That costs nothing and starts working if the optional patch (§12.4) lands.
Why the voice workspace (`~/.mac-agent/workspace/glasses/frames/`):
- The voice brain's cwd is `~/.mac-agent/workspace` (`D/agentd/service.py:135-137`, `ensure_voice_brain` at `:1427`).
  Claude Code runs in permission mode `auto` (`D/macd/brain/claude_brain.py:964-968`). Reads inside cwd are not escalated.
  A read outside cwd could be escalated by Claude Code's classifier into a confirmation
  (`_can_use_tool`, `D/macd/brain/claude_brain.py:1274-1296`).
- The safety gate allows `Read` of any non-sensitive path for voice (`_file_tool`, `D/macd/brain/gate.py:1157-1172`).
  `workspace` is one of the few `~/.mac-agent` dirs a tool may use (`MAC_WRITABLE`, `D/macd/brain/gate.py:143-144`).
  Never put frames in `run/`, `chat/` or `agent/state` (`MAC_PRIVATE`, `D/macd/brain/gate.py:139-141`).
- Formats: whatever Claude Code's Read accepts as an image (JPEG/PNG/GIF/WebP). Glasses sends JPEG. Keep it ≤ ~1568 px
  on the long edge and ≤ ~1 MB (an Glasses-side limit for latency. OpenValet imposes none). Prune old frames
  (for example keep the last 20) because the workspace is the agent's own folder.

## 7. subscribe and stream semantics

- **A connection receives no conversation events until it subscribes.** Sinks attach only through `subscribe`
  (`D/agentd/server.py:388-404`).
- `{"op":"subscribe","conv":"voice:local"}` → `{"boot","seq"}` = current position. Live only from there.
  `{"op":"subscribe","conv":"voice:local","after":{"boot":B,"seq":N}}` replays every buffered event with `seq > N` and then
  goes live, atomically (`D/agentd/stream.py:55-62`, `T/agentd/test_api_contract.py:478-489`).
- `gap` error (`data: {"boot","oldest_seq"}`) when the boot differs, the position is too old, or it is ahead
  (`D/agentd/stream.py:48-53`). Recovery: `status` to rebuild, then subscribe without `after` (as chatd does,
  `D/chatd/runner.py:362-380`).
- Every event carries `conv, boot, seq`, with seq monotonic per conversation. Track the last applied `(boot, seq)` and resume
  from it after a reconnect.
- **Voice epoch filter (B1):** a voice-turn event is delivered only to connections whose `client_epoch`
  matches the turn's epoch (`D/agentd/server.py:61-64`, `D/agentd/service.py:233-240`). Events with no turn
  (`question`, `question_closed`, `status` without turn, `interrupted`) reach every subscriber.
- Order to use on connect, the same as macd (`D/macd/brain/remote.py:581-594`): `hello` → `subscribe` → `status`
  (read `alive`, `running`, `question`) → interrupt orphaned turns of this epoch, if any.

## 8. Events for one ask (voice)

All defined at `D/agentd/schema.py:832-956` and emitted from `Conversation._on_event`
(`D/agentd/service.py:400-463`). Real sequence from the contract test: `text, tool_start, tool_end, say, text, done`
(`T/agentd/test_api_contract.py:152-168`).

```json
{"ev":"text","conv":"voice:local","boot":"9f2c","seq":41,"turn":1,"turn_uid":"9f2c:voice:local:e1:1","text":"Let me"}
{"ev":"text","conv":"voice:local","boot":"9f2c","seq":42,"turn":1,"turn_uid":"…","text":"","tool_follows":true}
{"ev":"tool_start","conv":"voice:local","boot":"9f2c","seq":43,"turn":1,"turn_uid":"…","tool":"Read","tool_use_id":"toolu_01","narration":"Looking at the photo"}
{"ev":"tool_end","conv":"voice:local","boot":"9f2c","seq":44,"turn":1,"turn_uid":"…","tool":"Read","tool_use_id":"toolu_01","is_error":false}
{"ev":"say","conv":"voice:local","boot":"9f2c","seq":45,"turn":1,"turn_uid":"…","text":"One sec, checking the label."}
{"ev":"text","conv":"voice:local","boot":"9f2c","seq":46,"turn":1,"turn_uid":"…","text":"That's a bottle of "}
{"ev":"text","conv":"voice:local","boot":"9f2c","seq":47,"turn":1,"turn_uid":"…","text":"olive oil."}
{"ev":"done","conv":"voice:local","boot":"9f2c","seq":48,"turn":1,"turn_uid":"…","data":{"duration_s":4.81,"cost":0.012}}
```

| ev | meaning | Glasses action |
|---|---|---|
| `text` | **Streaming deltas** (Claude partial messages, `D/macd/brain/claude_brain.py:1606-1611`). `"\n"` marks a new text block (`:1598`). `text:"" , tool_follows:true` means the text so far was a step line, not the answer (`:1605`, `D/agentd/service.py:412-416`). | Append to the answer buffer. On `tool_follows`, clear the buffer (agentd does the same, `D/agentd/service.py:414,419`). Stream sentences to TTS if desired. |
| `say` | an interim spoken line from the model's `mcp__mac__say` tool (`D/macd/brain/claude_brain.py:105,825`) | speak now, keep it out of the answer |
| `tool_start` / `tool_end` | tool progress. `narration` is a short spoken phrase (voice only) | optional "working…" cue on the glasses |
| `confirm` | **safety-gate confirmation** (outward action): `question_id, summary, target, question?, detail?` (`D/agentd/schema.py:875-882`, opened at `D/agentd/service.py:807-816`) | speak `question` or `summary`, listen for yes/no, send `confirm` (below) |
| `question` / `question_closed` | free-standing questions (route/folder/restart/profile) are **chat-only** in practice. `question_closed.outcome` ∈ approved/denied/changed/answered/expired/skipped (`D/agentd/schema.py:108-115,885-902`) | on `question_closed` for an open confirm, stop listening |
| `attach` | the model attached a file (`attach_id, path, caption`) (`D/agentd/service.py:483-492`) | optional: tell the user, or send a thumbnail |
| `status` | `data` holds informational keys: `alive`, `waiting_for:"desktop"`, `notify{title,body,path?}`, `chrome_connected`, `session_title`, `reset_voice`, `go_to_sleep`, `rename`, `handoff_done`, `connect_check` (`D/agentd/schema.py:913-922`, macd handling `D/macd/brain/remote.py:688-737`) | track `alive`. Ignore the rest, or show `notify` |
| `done` | **terminal, success or interrupted**: `data{duration_s, interrupted?, cost?}` (`D/agentd/schema.py:925-935`) | finalize: answer = buffer.trim() |
| `error` | **terminal on failure, and there is NO `done` after it** (`D/agentd/service.py:452-463`, `:566-571`). `kind` ∈ auth, rate_limit, network, cli_missing, timeout, internal, model, paused (`D/agentd/schema.py:76-86`). `message` may be `""` (`T/agentd/test_api_contract.py:205`) | speak a per-kind line |
| `interrupted` | a turn was cut by an agentd restart (`uid, text`) (`D/agentd/service.py:998-999`) | tell the user and offer to re-ask |

The voice answer is **not** stored for later collection (voice turns never enter `unacked`,
`D/agentd/service.py:510-513`, `T/agentd/test_api_contract.py:288`). The adapter must accumulate it from events.

### Answering a confirmation ("yes")
```json
{"id":7,"op":"confirm","conv":"voice:local","question_id":"q_ab12","approved":true}
→ {"id":7,"ok":true,"data":{"applied":true}}
then {"ev":"question_closed",...,"question_id":"q_ab12","outcome":"approved"} and the turn continues
```
(`D/agentd/service.py:1544-1553`, `T/agentd/test_api_contract.py:307-321`). A wrong, closed or expired id gets
`stale_question` and is never applied (`T/agentd/test_api_contract.py:323-350`).
**The voice window is 10 s (+1 s)**: `VOICE.confirm_window_s = 10.0` (`D/agentd/brains.py:31`, applied at
`D/agentd/service.py:810`). After that the question expires and the action is denied. The glasses round trip
(speak the prompt → user says "yes" → STT → Wi-Fi → `confirm`) must fit inside 10 s. Classify yes/no on the phone or in the adapter.
The rules agentd uses for chat are at `D/agentd/questions.py:24-58`; voice uses `macd.phrases.classify_confirmation`.
`"no"` → `approved:false`. "No, stop everything" → the cancel sequence below.

## 9. Cancel and stop

- **Stop the current turn:** `{"op":"interrupt","conv":"voice:local","turn":N}` → `{"stopped":bool}` and then a
  `done` with `data.interrupted:true` (`D/agentd/service.py:1528-1530`, `Conversation.interrupt` `:777-789`).
- **Cancel during a confirmation, in this order on one connection:** `confirm{approved:false}` → `revoke_all` →
  `interrupt`. Order is guaranteed, so no approval token window remains (`T/agentd/test_api_contract.py:352-366`).
- `steer{turn,text}`: add words to the running turn. A steer for **just-finished** turn N starts a new query
  on the same turn and uid (`D/agentd/service.py:1505-1526`, `T/agentd/test_api_contract.py:171-203`).
  **Use a new `ask` with a new turn number for new questions.**
- `reset{hard?}`: fresh session next time. `hard` also stops the turn and agents (`D/agentd/service.py:1643-1653`).
- Do **not** use `stop_other`: for a voice client it stops **every chat (WhatsApp) turn** (`D/agentd/service.py:1536-1542`).
- `cancel` is app-only (`D/agentd/schema.py:1006`).

## 10. Concurrency rules

- One running turn per conversation. `ask` during a running turn gets `busy` (`D/agentd/service.py:1450-1452`). Each conversation has its own
  brain (Claude CLI process). `voice:local` runs in parallel with WhatsApp chats. The rate-limit breaker
  (`svc.breaker`) and the desktop lock are shared (`status{waiting_for:"desktop"}`).
- **One voice owner (V2):** a `hello` with `voice:local` under a new epoch makes that epoch current and
  **interrupts a running turn of another epoch** (`D/agentd/service.py:1379-1392`,
  `T/agentd/test_api_contract.py:430-445`). Each epoch then sees only its own turn events.
- **No headless voice:** when the last voice connection of an epoch closes, its running turn is interrupted
  after `VOICE_GRACE_S = 3.0` s (`D/agentd/service.py:72,1394-1411`). The adapter must keep **one persistent**
  agentd connection, independent of the phone's Wi-Fi link. If the phone drops, the turn keeps running and
  the adapter buffers the answer for the phone.
- Side connections (voice token, `conversations: []`) do not count as the voice owner and do not migrate
  (`D/agentd/server.py:273-275`, `T/agentd/test_api_contract.py:215-238`).

**Which kind for Glasses: `voice`.**
- `chat` is impossible without changes. Its token is never on disk (§5). It also needs a profile created through an app
  token, and it brings chat-only machinery the glasses do not want: router questions, folder approval, `ack`/unacked, and capability
  limits (`D/agentd/service.py:617-647`). chatd would ignore a non-WhatsApp channel (`D/chatd/runner.py:354,494`),
  but that does not help.
- `app` cannot ask.
- `voice` is the owner's full-power assistant (no capability check, `D/macd/brain/gate.py:348`). It has an explicit `confirm` op,
  spoken-style answers, `say` and narration. That fits glasses UX.
- Conflict with macd: **none while `brain.mode = "local"`** (today's setting), because macd never says hello on `voice:local`.
  If the user switches macd to `remote`, macd and Glasses share `voice:local` and one Claude session. A hello from
  either side interrupts the other's running turn, and asks get `busy` while the other runs. Mitigation: Glasses says
  hello once and stays connected (no reconnect churn), and it shows "Mac is busy" on `busy`. Section 12.5 has the clean fix.

## 11. When OpenValet is not running

| Situation | What the adapter sees | Behaviour |
|---|---|---|
| OpenValet.app quit | **nothing changes**: agentd/chatd run under launchd macsvc | Glasses keeps working (only macd's local mic/TTS stops) |
| macsvc stopped (services off) | `agent.sock` missing or refusing (`ENOENT`/`ECONNREFUSED`), `voice-token` deleted (`D/macsvc/__main__.py:296-299`) | report "OpenValet backend offline" to the phone. Retry with backoff 0.2, 0.5, 1, 2, 4, 8, 10 s (the same as macd/chatd, `D/macd/brain/remote.py:54`, `D/chatd/agent_client.py:28`) |
| agentd crashed/restarting | connection EOF, new `boot` on reconnect, `hello.interrupted` may list our turn | end the open turn as "interrupted, please ask again". Subscribing with the old boot gets `gap`, so subscribe fresh |
| macsvc restarted | new tokens → `unauthorized` with the cached token | re-read `voice-token` and retry |
| agentd updated to a new API | `version_mismatch` and close | do not retry fast. Surface "OpenValet API changed (got X, expected 1.3)" |
| Claude CLI missing or no auth | `error{kind:"cli_missing"|"auth"}` per turn. `status.alive` false | speak a plain line |

## 12. Recommendation

### 12.1 Adapter design (zero OpenValet changes)
1. **Glasses Adapter** (Mac, owned by Glasses) keeps **one** persistent agentd connection:
   read `~/.mac-agent/run/voice-token` → `hello{api:"1.3", client:"glasses-adapter/x", client_epoch:<per process>,
   conversations:["voice:local"]}` → `subscribe{conv}` (with `after` when resuming) → `status{conv}`.
2. Phone → adapter (Glasses WebSocket protocol, unchanged in spirit): `{question text, jpeg}`. The adapter saves the JPEG to
   `~/.mac-agent/workspace/glasses/frames/<ts>-<turn>.jpg` and sends `ask{conv:"voice:local", turn:++n, text:<transcript + path note>,
   attachments:[{path, kind:"image", name}]}`.
3. agentd events → phone: map `text`/`say`/`tool_*`/`confirm`/`done`/`error` to Glasses messages (deltas for low
   latency, and a final answer on `done`). `confirm` → the phone speaks it and listens. Its yes/no comes back as `confirm{question_id, approved}`
   within 10 s.
4. Phone "stop" → `interrupt{turn}`. "No" during a confirm → the cancel sequence (§9).
5. Do not send `voice_settings`, `set_name` or `set_language`. They change OpenValet's global voice settings
   (`D/agentd/service.py:1691-1700`). The defaults come from OpenValet's own config.
6. Language/runtime: any client that can open an AF_UNIX stream works (Bun `Bun.connect({unix})`, Python asyncio,
   etc.). `D/chatd/agent_client.py` and `D/macd/brain/remote.py:99-191` (`AgentLink`) are the reference client
   behaviour to mirror: id-matched futures, ordered writes, events dispatched in order, fail pending calls on EOF.

### 12.2 Caveat: first voice hello migrates macd's local session
The first non-side voice `hello` runs `_migrate_voice` once (`D/agentd/service.py:1384-1385,1413-1425`). It copies
macd's **local** brain `session_id` from `~/.mac-agent/state.json` into agentd's `voice:local`. agentd would then
resume the **same Claude session** that macd's in-process brain is using, which means two CLI processes on one session file.
Zero-change mitigation: after the first hello, send `warm{conv}` then `reset{conv, hard:false}`. `warm` builds the brain
(`D/agentd/service.py:1655-1663`) and `reset` makes it drop the session id and save `None`
(`D/macd/brain/claude_brain.py:1388-1393`), so Glasses gets its own session. Shared long-term memory
(`~/.mac-agent/workspace/memory.md`, `D/agentd/service.py:143-145`) still applies, which is desirable.
Do it once and persist a flag on the Glasses side.

### 12.3 Other caveats
- The voice persona is "Mac, a voice-first assistant…" speaking through TTS. That suits glasses, but answers assume
  the Mac speaker, not glasses. The per-ask text note (§6) tells the model the user is on camera glasses.
- An ask during a running turn gets `busy`. Glasses should either queue, or `interrupt` then ask (macd's choice:
  `BUSY` line, `D/macd/brain/remote.py:52`).
- The live agentd is a release snapshot (§1). The adapter must re-check `API_VERSION` after each OpenValet update.

### 12.4 Optional OpenValet patch (not required): honour `ask.attachments`
Smallest useful change: in `Service.ask` (`D/agentd/service.py:1446-1469`), for each attachment append a line such as
`[Attached image: <path>]` to the text before `_new_turn` (or to `t.note`), after validating that the path is a
regular file outside `MAC_PRIVATE`. This also fixes WhatsApp images that are currently dropped (`D/chatd/runner.py:1011-1016`).
It is not needed for Glasses, because §6's text note does the same, so no `openvalet.patch` was written.

### 12.5 Future (only if macd goes `remote`): a dedicated glasses conversation
A conv such as `glasses:main` with voice semantics would remove any contention with macd on `voice:local`.
That needs changes to `server._hello` (allowed convs for voice, `D/agentd/server.py:252-253`), `conv_kind`
(`D/agentd/service.py:190-194`), and the epoch rules. That is a larger patch, so defer it until it is actually needed.

## 13. Quick reference: errors (`D/agentd/schema.py:43-73`)
Closing: `bad_frame, hello_required, unauthorized, version_mismatch, slow_client`. Non-closing:
`forbidden` (op not allowed for kind), `forbidden_conversation`, `unknown_op`, `bad_args`, `busy`,
`stale_question`, `paused`, `gap`, `internal`, plus profile/task codes.
