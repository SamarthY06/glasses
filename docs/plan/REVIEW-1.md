# Review round 1: findings and resolutions

Scope: `docs/plan/PLAN.md`, `protocol/PROTOCOL.md`, `protocol/schemas/`. There were 33 findings: 17 from the feasibility lens (#1–#17) and 16 from the gaps lens (#18–#33), numbered in the order given.
Result: **33 accepted, 0 rejected.** Three topics came in more than once and were each fixed once: deep-link security (#3, #15, #20), FGS permissions (#5, #25) and `say` TTS (#7, #28).
For finding #29, the reviewer offered two options. We took option A (per-IP limit). The device-binding sub-suggestion was declined, and the reason is given in that row.

## How the findings were checked
- **MCP SDK stdio transport.** We read `dist/esm/server/stdio.js` from SDK 1.30.0 and 1.32.2. `start()` registers only `data` and `error`. `onclose` is called only from `close()`. `send()` uses `stdout.once('drain')`. Findings #1 and #9 are confirmed.
- **DAT 1.1.0.** We ran `javap` on `mwdat-speech` and `mwdat-camera` classes.jar. `Speech` has `start(): DatResult`, `stop()`, and StateFlows for `state`, `transcriptions`, `locale` and `errors`. `SpeechConfiguration(CoroutineDispatcher)` takes nothing else. `TranscriptionResult(text, isFinal, confidence)` is a data class. `Stream.capturePhoto(): DatResult<PhotoData, CaptureError>`. Findings #2 and #6 are confirmed.
- **Bun body limit.** We ran a local test of `Bun.serve({maxRequestBodySize: 1024})` with a 4 KiB PUT. It returned `413` with an **empty body**, before the handler ran. Finding #10 is confirmed.
- **macOS `say`.** Running `echo "-hello there" | say -f - -o t.aac --file-format=adts --data-format=aac` produced a valid ADTS stream (sync word `FFF9`), and the leading `-` caused no problem. So the per-sentence ADTS design in #7/#28 works.
- **Toolchain.** `/opt/homebrew/share/android-commandlinetools/platform-tools/adb` exists, and `gradle --version` reports 9.9.3. Finding #17 is confirmed.
- **Schemas.** After the edits, every `examples` entry passes Ajv 2020 in strict mode, and the negative cases are still rejected.

## Findings

| # | Sev | Area | Verdict | What changed |
|---|---|---|---|---|
| 1 | major | relay exit on stdin EOF | ACCEPTED (verified in SDK source) | PLAN §5 `mcp/server.ts`: `process.stdin.once('end'/'close')` → `shutdown('mcp_closed')`, with `transport.onclose` kept as a second trigger. The graceful-shutdown paragraph lists stdin end/close. The §7 stdio test says "stdin `end`". R8 is updated. |
| 2 | major | DAT Speech API mismatch | ACCEPTED (verified with javap) | PLAN §6.9 `GlassesSpeechToText`: `before = transcriptions.value`, `start()`, `drop(1).filter { it !== before }`, and `isFinal` → Final. `finish()` = `stop()` plus a 1 s bounded wait, after which the last partial becomes Final. The language tag is ignored, and `locale` is shown in Diagnostics. `Ports.kt` SpeechToText KDoc now says this. `AudioDiagnostics.glassesLocale` was added. New test `GlassesSpeechToTextTest` uses a stale-final fake StateFlow. |
| 3 | major | adb deep-link `&` quoting | ACCEPTED | PROTOCOL §10 and PLAN §9.2 `install-apk.sh`: `adb shell "am start -n dev.openvalet.glasses/.MainActivity -a dev.openvalet.glasses.PAIR --es pair_uri '$URI'"`. This also covers #15 and #20. |
| 4 | major | `MediaButtonReceiver` crash | ACCEPTED | PLAN §6.2: the receiver was removed (with the reason stated). §6.10: `setMediaButtonReceiver(null)`. §11.2 no longer lists the receiver. |
| 5 | major | Android 14 FGS prerequisites | ACCEPTED | PLAN §6.2 adds `CHANGE_NETWORK_STATE`. §6.7: the type mask comes from `FgsTypes.fgsTypesFor(granted)` (microphone only if RECORD_AUDIO is granted). `startForeground` is wrapped in try/catch, with a notification and `stopSelf()` on failure. New `FgsTypesTest`. |
| 6 | minor | photo fallback when not streaming | ACCEPTED (verified with javap) | PLAN §6.9 selector: the photo source is chosen only while `stream.state == STREAMING`. A paused or not-started stream goes straight to the phone camera. R3 now mentions experimental `Camera.photo` as a later flagged option. The selector test covers this. |
| 7 | minor | `say` vs 1.5 s audio wait | ACCEPTED | `say` is now per-sentence ADTS AAC streaming, with text passed on stdin (`-f -`). PROTOCOL §2/§5.3 updated. `reply.audio.mime` enum gains `audio/aac` (schema plus a new example). TtsProvider mime is now `audio/mpeg`/`audio/aac`. D3 note updated. `tts/say` test added. §11 says a new mime is additive. |
| 8 | minor | on-device recognizer errors 11/12/13 | ACCEPTED | PLAN §6.10: on-device mode is used only if `isOnDeviceRecognitionAvailable`. Errors 11/12/13 map to an internal on-device-unavailable result, which switches to `createSpeechRecognizer` for the process and retries once. `SttErrorMapperTest` rows added. |
| 9 | minor | stdout writer backpressure | ACCEPTED (verified in SDK source) | PLAN §5 `log.ts`: `installStdoutGuard()` returns `mcpStdout`, a real `Writable` over `rawStdoutWrite` that forwards `drain`. The stdio test sends a burst of 500 notifications. |
| 10 | minor | Bun `maxRequestBodySize` drops the JSON 413 | ACCEPTED (verified locally) | PLAN §5 `http/frames.ts` checks `Content-Length` first (missing → 411, too big → JSON `413 E_TOO_LARGE`). Bun's limit is raised to 4 MiB as a backstop. PROTOCOL §5 table updated. Route test added. |
| 11 | minor | kotlinx forward compatibility | ACCEPTED | PLAN §6.5 `ProtocolModels`: `type` is read from a JsonObject and unknown types are skipped. `status.state` is a String mapped to `UNKNOWN`. `encodeDefaults = true`. PROTOCOL §2.1/§11 say the phone ignores unknown types. `common.delivery_state` description says clients tolerate unknown values. RelayClientTest case added. |
| 12 | minor | missing coroutines-test | ACCEPTED | PLAN §6.1 test row: `kotlinx-coroutines-test` 1.11.0 and `okhttp-mockwebserver` 4.12.0 as explicit `testImplementation`. |
| 13 | minor | Samsung SCO capture needs MODE_IN_COMMUNICATION | ACCEPTED | PLAN §6.10 `BluetoothAudioRoute`: save the mode, set MODE_IN_COMMUNICATION, then setCommunicationDevice. `close()` clears the device and restores the mode. `AudioDiagnostics.captureDevice` was added. |
| 14 | minor | 4429 contradiction | ACCEPTED | 4429 was removed from PROTOCOL §5.2 and the §6.2 table. A lockout is always HTTP 429, and the phone retries after 60 s (§6.2 note). |
| 15 | minor | BROWSABLE `glasses://pair` hijack | ACCEPTED (merged with #20) | See #20. |
| 16 | minor | permission payload reaches the relay | ACCEPTED | PLAN §5 `mcp/permission.ts`: the parser keeps only `tool_name` and never passes `params` to the logger. PROTOCOL §9.1 and PLAN §10 say this. New test checks that `input_preview` and `description` never appear in logs or `/v1/status`. |
| 17 | minor | "adb not installed" is wrong | ACCEPTED (verified) | PLAN §9.2 `setup-mac.sh` installs packages only if they are missing, and notes that all of them are present today. `env.sh` puts `$ANDROID_HOME/platform-tools` first on PATH. |
| 18 | blocker | nothing auto-approves `reply` | ACCEPTED | WP4 now owns `.claude/settings.json` with `permissions.allow = ["mcp__glasses__reply"]` (PLAN §0.2 D1, §9.2, §11.4). D1 stays open only for `view_image`/`progress`. CLAUDE.md tree now includes `.claude/settings.json`. PROTOCOL §9.6 updated. |
| 19 | blocker | dev sessions start a live relay | ACCEPTED | `start-relay.sh` exports `GLASSES_CHANNEL_SESSION=1`. Without it (and without standalone), `index.ts` runs **dormant**: MCP tools only, no HTTP/WS bind, and tools say so (PLAN §5 index/config/env table, §9.1, §9.2, PROTOCOL §9). Stdio dormant test added. README note added. |
| 20 | major | pairing deep link security | ACCEPTED | The filters are split. The BROWSABLE `glasses` filter is for the DAT callback only. Pairing uses the non-BROWSABLE action `dev.openvalet.glasses.PAIR` with a `pair_uri` extra. A browsable `glasses://pair` is rejected. A **confirm screen** (Mac name and hosts) is mandatory before saving. New pure `settings/PairIntentRouter.kt` plus a test. PROTOCOL §10, PLAN §6.2/§6.3/§6.8/§10 updated. The token's brief exposure in the Mac's `adb` argv and logcat is documented in PLAN §10 (pair over USB only, on the user's own Mac). |
| 21 | major | stacked frame waits on the critical path | ACCEPTED | The relay notifies at once. The frame wait moved into `view_image` (`frames.waitFor`, `status waiting_frame`, then "No image for this turn (frame_error=missing)"). The phone sets `has_frame = select() != null` and never awaits capture (`captureWaitMs` and the 1 s wait were removed). Updated: PROTOCOL §1, §3.2, §4.2, §4.3, §7, §8.1, §8.2, §9.4. Schemas: `ask`, `mcp_channel_meta`, `mcp_tool_view_image_input` and `common.delivery_state` descriptions. PLAN §2.1, §3.1, §3.2, §5 pipeline/frames, §7 tests, §8 latency. |
| 22 | major | frame bytes not kept for reset/retry | ACCEPTED | PLAN §6.5 and `Ports.kt` `uploadFrame` KDoc: the exact JPEG is kept per turn (current turn plus one older) until terminal or cancel. After reset or link-up following a failed PUT, the same bytes are re-PUT in parallel with the ask. PROTOCOL §4.1 updated. RelayClientTest cases added. |
| 23 | major | RelayGateway has no lifecycle | ACCEPTED | `Ports.kt` RelayGateway gains `start(scope)`, `stop()` (close 1000, idempotent) and `consumed(turnId)`. `GlassesSessionService` calls them next to `glasses.link`. AppGraph note and RelayClientTest updated. |
| 24 | major | settings snapshot and main-thread SDK init | ACCEPTED | `SessionOrchestrator` takes `StateFlow<GlassesSettings>` and builds `SessionConfig` per `BeginTurn`. `GlassesModule` gains an `appScope` constructor parameter and runs `Wearables.initialize` there on Default (status is Connecting, or SdkUnavailable on failure). §11.5 contract and AppGraph wiring updated. Orchestrator test added. |
| 25 | major | Start crashes when permissions are denied | ACCEPTED (merged with #5) | In addition to #5: `FgsTypes.canStart(granted)` (false without RECORD_AUDIO). `SessionServiceController.start` returns `MISSING_PERMISSIONS`, and the UI routes to the Onboarding checklist. |
| 26 | major | token rotation never reaches the running relay | ACCEPTED (watch option) | `auth/token.ts` gains `watchToken(path, onChange)` (fs.watch, 200 ms debounce). On change the relay swaps the guard token and calls `closeAll(4401)`. `pair --rotate` is safe while running. `start-relay.sh --rotate-token` runs it first. PROTOCOL §6.2 4401 row updated. Test added. |
| 27 | major | uncaught exception kills Glasses | ACCEPTED | PLAN §5: exit triggers are signals, stdin end/close, or MCP transport failure only. `uncaughtException`/`unhandledRejection` are logged and the relay continues. Pipeline handlers fail only their turn with `E_INTERNAL`. Test: a throwing route handler leaves the relay serving. |
| 28 | major | `say` misses the audio window | ACCEPTED (merged with #7) | See #7 (ADTS per-sentence option). |
| 29 | minor | frame PUT rate limit per device is impossible | ACCEPTED (option A) | PROTOCOL §5.2: frame PUTs are limited per source IP (60/min). Asks stay per `device_id`. PLAN §5 `http/frames.ts` updated. The suggestion to bind frames to the asking device was **not** taken: v1 has one shared token and no device identity on HTTP, so a header would be unauthenticated and add nothing. The 409-on-different-bytes rule already prevents overwriting. |
| 30 | minor | error classification order and ack on rejection | ACCEPTED | PROTOCOL §2.1 defines the order: JSON/type string → unknown type → text length → schema. §3.2/§4.2/§8.1: a rejection error replaces the ack and satisfies the phone's ack wait. PLAN §5 `wire.ts`/`pipeline.ts` and fixtures per case. |
| 31 | minor | glasses drop mid-turn | ACCEPTED | PLAN §6.4.1 adds rows for Listening (GLASSES STT) + GlassesChanged(not Ready) → Ready + Earcon(ERROR), and for Speaking + GlassesChanged → continue. §6.10: `setHandleAudioBecomingNoisy(false)` plus a 5 s stall watchdog → FAILED. Watchdog test added. |
| 32 | minor | permission stall UX | ACCEPTED | PROTOCOL §4.3/§7/§8.1/§9.1 and PLAN §5 pipeline: soft and ask timers pause while `waiting_permission` and resume on the next tool call for that turn. The status is attributed only when exactly one Glasses turn is delivered and unanswered. Pipeline tests added. |
| 33 | minor | undefined trigger files, events buffer, local.properties | ACCEPTED | Added `ui/ScreenTriggerSource.kt` and `service/NotificationTriggerSource.kt` to the WP2 tables. `events` = `MutableSharedFlow(replay 0, extraBufferCapacity 64)`, and terminal events are re-emitted until `consumed`. `android/local.properties` is recorded as generated, git-ignored and written by WP4. |


## Contract changes the work packages must pick up
- **`core/Ports.kt`:** `RelayGateway.start/stop/consumed`, new KDoc for `uploadFrame` and `SpeechToText.listen/finish`, and the `events` buffer contract.
- **`GlassesModule` constructor:** new `appScope: CoroutineScope` parameter. **`AudioDiagnostics`:** new `captureDevice` and `glassesLocale` fields.
- **`SessionOrchestrator`:** takes `StateFlow<GlassesSettings>`. `BeginTurn` no longer carries `frameAt`, and `SessionConfig.captureWaitMs` was removed.
- **Protocol (still v1, additive or clarifying):**
  - `audio/aac` mime
  - the frame wait now lives in `view_image`
  - rejection replaces ack
  - 4429 removed
  - PUT `Content-Length` and 411
  - per-IP frame rate limit
  - classification order
  - pairing via the explicit PAIR intent plus a confirm screen
- **Ownership:**
  - WP4 gains `.claude/settings.json` and writes the generated `android/local.properties`.
  - WP2 test ownership gains `service/`.
  - WP2 gains `service/FgsTypes.kt`, `service/NotificationTriggerSource.kt`, `ui/ScreenTriggerSource.kt` and `settings/PairIntentRouter.kt`.
  - The four packages still own disjoint files.
