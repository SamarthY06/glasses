package dev.openvalet.glasses.core

import dev.openvalet.glasses.core.SessionEffect.BeginTurn
import dev.openvalet.glasses.core.SessionEffect.CancelTurn
import dev.openvalet.glasses.core.SessionEffect.EnqueueSpeech
import dev.openvalet.glasses.core.SessionEffect.ExpectChunks
import dev.openvalet.glasses.core.SessionEffect.FinishListening
import dev.openvalet.glasses.core.SessionEffect.ListenForConfirm
import dev.openvalet.glasses.core.SessionEffect.SendAnswer
import dev.openvalet.glasses.core.SessionEffect.SendAsk
import dev.openvalet.glasses.core.SessionEffect.SendReset
import dev.openvalet.glasses.core.SessionEffect.Speak
import dev.openvalet.glasses.core.SessionEffect.StartReplyTimer
import dev.openvalet.glasses.core.SessionEffect.StopConfirmListening

data class Transition(val state: SessionState, val effects: List<SessionEffect>)

/** Longest ask text the protocol accepts (PROTOCOL §7). */
const val MAX_ASK_CHARS = 2_000

/** "Lost connection" is spoken at most once per this many ms. */
const val LOST_CONNECTION_QUIET_MS = 60_000L

/**
 * The session state machine (PLAN §6.4.1). Pure and total: every (phase, event) pair yields a
 * transition, unknown combinations keep the state and emit nothing.
 */
fun reduce(s: SessionState, e: SessionEvent, cfg: SessionConfig, newTurnId: () -> String): Transition {
    // Session-wide events first.
    when (e) {
        SessionEvent.Stop -> {
            val open = s.phase.turnId
            return Transition(
                s.copy(phase = Phase.Off, partial = "", statusLine = null),
                if (open != null) listOf(CancelTurn(open, true)) else emptyList(),
            )
        }
        is SessionEvent.LinkChanged -> return onLink(s, e)
        is SessionEvent.GlassesChanged -> return same(s.copy(glasses = e.status))
        is SessionEvent.Adapter -> {
            val ev = e.event
            if (ev is AdapterEvent.Backend) return onBackend(s, ev.info)
            val turn = ev.turnId
            if (turn == null) {
                // Connection-level error: informational only.
                return if (ev is AdapterEvent.Failed) same(s.copy(statusLine = ev.message)) else same(s)
            }
            if (turn != s.phase.turnId) return same(s)
        }
        else -> Unit
    }

    return when (val p = s.phase) {
        Phase.Off -> if (e == SessionEvent.Start) {
            same(s.copy(phase = resting(s.link)))
        } else {
            same(s)
        }
        Phase.Idle, Phase.Ready -> idle(s, e, newTurnId)
        is Phase.Listening -> listening(s, p, e, cfg)
        is Phase.Answering -> answering(s, p, e, cfg, newTurnId)
        is Phase.Confirming -> confirming(s, p, e, cfg, newTurnId)
    }
}

private fun same(s: SessionState) = Transition(s, emptyList())

private fun resting(link: LinkStatus): Phase = if (link is LinkStatus.Connected) Phase.Ready else Phase.Idle

private fun isStartKind(t: Trigger) = t.kind == TriggerKind.PRESS || t.kind == TriggerKind.TOGGLE

private fun beginTurn(s: SessionState, newTurnId: () -> String, extra: List<SessionEffect> = emptyList()): Transition {
    val id = newTurnId()
    return Transition(
        s.copy(phase = Phase.Listening(id), partial = "", spokenText = "", statusLine = null, frameSource = null),
        extra + BeginTurn(id),
    )
}

private fun endTurn(s: SessionState, summary: TurnSummary?, effects: List<SessionEffect>): Transition =
    Transition(
        s.copy(phase = resting(s.link), partial = "", statusLine = null, lastTurn = summary ?: s.lastTurn),
        effects,
    )

private fun onLink(s: SessionState, e: SessionEvent.LinkChanged): Transition {
    val wasConnected = s.link is LinkStatus.Connected
    val phase = when (s.phase) {
        Phase.Idle, Phase.Ready -> resting(e.link)
        else -> s.phase
    }
    var next = s.copy(link = e.link, phase = phase)
    val effects = mutableListOf<SessionEffect>()
    val lost = wasConnected && e.link is LinkStatus.Disconnected
    val quiet = s.lostSpokenAtMs?.let { e.atMs - it < LOST_CONNECTION_QUIET_MS } ?: false
    if (lost && s.phase != Phase.Off && !quiet) {
        effects += Speak(Wording.LOST_CONNECTION)
        next = next.copy(lostSpokenAtMs = e.atMs)
    }
    return Transition(next, effects)
}

private fun onBackend(s: SessionState, info: BackendInfo): Transition {
    val link = s.link
    return if (link is LinkStatus.Connected) same(s.copy(link = link.copy(backend = info))) else same(s)
}

private fun idle(s: SessionState, e: SessionEvent, newTurnId: () -> String): Transition = when (e) {
    is SessionEvent.Triggered -> if (isStartKind(e.trigger)) beginTurn(s, newTurnId) else same(s)
    is SessionEvent.ResetRequested -> Transition(s, listOf(SendReset(e.hard), Speak(Wording.STARTING_FRESH)))
    else -> same(s)
}

private fun listening(s: SessionState, p: Phase.Listening, e: SessionEvent, cfg: SessionConfig): Transition {
    val t = p.turnId
    return when (e) {
        is SessionEvent.RouteReady ->
            if (e.turnId == t) Transition(s, listOf(SessionEffect.Earcon(Earcon.LISTEN))) else same(s)
        is SessionEvent.Triggered -> when (e.trigger.kind) {
            TriggerKind.RELEASE, TriggerKind.TOGGLE -> Transition(s, listOf(FinishListening(t)))
            TriggerKind.INTERRUPT -> endTurn(s, null, listOf(CancelTurn(t, false)))
            TriggerKind.PRESS -> same(s)
        }
        is SessionEvent.SttPartial -> if (e.turnId == t) same(s.copy(partial = e.text)) else same(s)
        is SessionEvent.FrameCaptured -> if (e.turnId == t) same(s.copy(frameSource = e.source)) else same(s)
        is SessionEvent.SttFailed ->
            if (e.turnId == t) {
                endTurn(s, null, listOf(CancelTurn(t, false), SessionEffect.Earcon(Earcon.ERROR)))
            } else {
                same(s)
            }
        is SessionEvent.SttFinal -> {
            if (e.turnId != t) return same(s)
            val text = e.text.trim().take(MAX_ASK_CHARS)
            if (text.isEmpty()) {
                endTurn(s, null, listOf(CancelTurn(t, false), SessionEffect.Earcon(Earcon.ERROR)))
            } else {
                Transition(
                    s.copy(phase = Phase.Answering(t, text), partial = text, statusLine = null),
                    listOf(SendAsk(t, text, e.confidence), StartReplyTimer(t, cfg.replyTimeoutMs)),
                )
            }
        }
        else -> same(s)
    }
}

private fun answering(
    s: SessionState,
    p: Phase.Answering,
    e: SessionEvent,
    cfg: SessionConfig,
    newTurnId: () -> String,
): Transition {
    val t = p.turnId
    return when (e) {
        is SessionEvent.AskFailed ->
            if (e.turnId == t && !p.replied) {
                endTurn(s, summary(p, "", "unreachable"), listOf(CancelTurn(t, false), Speak(Wording.CANT_REACH_MAC)))
            } else {
                same(s)
            }
        is SessionEvent.Adapter -> adapterInTurn(s, e.event, t, p.transcript, p.replied, confirming = false, cfg)
        is SessionEvent.SpeechDrained ->
            if (e.turnId == t && p.replied) {
                endTurn(s, summary(p, s.spokenText, if (p.interrupted) "interrupted" else "answered"), emptyList())
            } else {
                same(s)
            }
        is SessionEvent.ReplyTimeout ->
            if (e.turnId == t && !p.replied) {
                endTurn(s, summary(p, s.spokenText, "timeout"), listOf(CancelTurn(t, true), Speak(Wording.NO_ANSWER)))
            } else {
                same(s)
            }
        is SessionEvent.FrameCaptured -> if (e.turnId == t) same(s.copy(frameSource = e.source)) else same(s)
        is SessionEvent.Triggered -> when (e.trigger.kind) {
            TriggerKind.INTERRUPT -> endTurn(
                s,
                summary(p, s.spokenText, "stopped"),
                listOf(CancelTurn(t, !p.replied), SessionEffect.Earcon(Earcon.SENT)),
            )
            TriggerKind.PRESS, TriggerKind.TOGGLE ->
                beginTurn(
                    s.copy(lastTurn = summary(p, s.spokenText, "barged-in")),
                    newTurnId,
                    listOf(CancelTurn(t, !p.replied)),
                )
            TriggerKind.RELEASE -> same(s)
        }
        else -> same(s)
    }
}

private fun confirming(
    s: SessionState,
    p: Phase.Confirming,
    e: SessionEvent,
    cfg: SessionConfig,
    newTurnId: () -> String,
): Transition {
    val t = p.turnId
    val back = Phase.Answering(t, p.transcript)
    return when (e) {
        is SessionEvent.ConfirmHeard -> {
            if (e.turnId != t || e.questionId != p.questionId) return same(s)
            val text = e.text.trim().take(MAX_ANSWER_CHARS)
            if (text.isEmpty()) {
                Transition(
                    s.copy(phase = back, statusLine = null),
                    listOf(SendAnswer(t, p.questionId, null, false), Speak(Wording.WONT_DO_IT)),
                )
            } else {
                Transition(s.copy(phase = back, statusLine = null), listOf(SendAnswer(t, p.questionId, text, null)))
            }
        }
        is SessionEvent.ConfirmSilent ->
            if (e.turnId == t && e.questionId == p.questionId) {
                Transition(
                    s.copy(phase = back, statusLine = null),
                    listOf(SendAnswer(t, p.questionId, null, false), Speak(Wording.WONT_DO_IT)),
                )
            } else {
                same(s)
            }
        is SessionEvent.AnswerTapped -> Transition(
            s.copy(phase = back, statusLine = null),
            listOf(StopConfirmListening(t), SendAnswer(t, p.questionId, null, e.approved)),
        )
        is SessionEvent.Adapter -> adapterInTurn(s, e.event, t, p.transcript, replied = false, confirming = true, cfg)
        is SessionEvent.ReplyTimeout ->
            if (e.turnId == t) {
                endTurn(
                    s,
                    TurnSummary(t, p.transcript, s.spokenText, "timeout"),
                    listOf(CancelTurn(t, true), Speak(Wording.NO_ANSWER)),
                )
            } else {
                same(s)
            }
        is SessionEvent.Triggered -> when (e.trigger.kind) {
            TriggerKind.INTERRUPT -> endTurn(
                s,
                TurnSummary(t, p.transcript, s.spokenText, "stopped"),
                listOf(CancelTurn(t, true), SessionEffect.Earcon(Earcon.SENT)),
            )
            TriggerKind.PRESS, TriggerKind.TOGGLE -> {
                val remaining = p.listenUntilMs - e.atMs
                if (remaining > 0) {
                    Transition(s, listOf(ListenForConfirm(t, p.questionId, "", remaining)))
                } else {
                    same(s)
                }
            }
            TriggerKind.RELEASE -> same(s)
        }
        else -> same(s)
    }
}

/** Longest answer text the protocol accepts. */
const val MAX_ANSWER_CHARS = 500

/** Adapter events for the current turn while Answering or Confirming. */
private fun adapterInTurn(
    s: SessionState,
    ev: AdapterEvent,
    t: String,
    transcript: String,
    replied: Boolean,
    confirming: Boolean,
    cfg: SessionConfig,
): Transition {
    val phase = s.phase
    return when (ev) {
        is AdapterEvent.Speak -> {
            if (ev.source == SpeakSource.NARRATION && !cfg.speakNarration) return same(s)
            val shown = if (ev.source == SpeakSource.NARRATION) s.spokenText else appendLine(s.spokenText, ev.text)
            Transition(s.copy(spokenText = shown), listOf(EnqueueSpeech(t, ev.index, ev.text)))
        }
        is AdapterEvent.Status -> {
            val line = statusLine(ev)
            if (ev.state == TurnState.SLOW && !confirming && !replied) {
                Transition(s.copy(statusLine = line), listOf(Speak(Wording.STILL_WORKING)))
            } else {
                same(s.copy(statusLine = line))
            }
        }
        is AdapterEvent.Confirm -> {
            if (replied) return same(s)
            val listen = (ev.expiresInMs - cfg.confirmMarginMs).coerceAtLeast(0)
            Transition(
                s.copy(
                    phase = Phase.Confirming(t, transcript, ev.questionId, ev.prompt, ev.receivedAtMs + listen),
                    statusLine = ev.prompt,
                ),
                listOf(ListenForConfirm(t, ev.questionId, ev.prompt, listen)),
            )
        }
        is AdapterEvent.ConfirmClosed -> {
            val expired = ev.outcome == "expired"
            if (confirming) {
                val p = phase as Phase.Confirming
                if (ev.questionId != p.questionId) return same(s)
                Transition(
                    s.copy(phase = Phase.Answering(t, transcript), statusLine = null),
                    listOfNotNull(StopConfirmListening(t), if (expired) Speak(Wording.CONFIRM_EXPIRED) else null),
                )
            } else if (expired) {
                Transition(s, listOf(Speak(Wording.CONFIRM_EXPIRED)))
            } else {
                same(s)
            }
        }
        is AdapterEvent.Reply -> {
            if (replied) return same(s)
            val effects = mutableListOf<SessionEffect>()
            if (confirming) effects += StopConfirmListening(t)
            effects += ExpectChunks(t, ev.chunks, ev.text)
            if (ev.interrupted) effects += SessionEffect.Earcon(Earcon.ERROR)
            Transition(
                s.copy(
                    phase = Phase.Answering(t, transcript, replied = true, interrupted = ev.interrupted),
                    spokenText = ev.text.ifBlank { s.spokenText },
                    statusLine = null,
                ),
                effects,
            )
        }
        is AdapterEvent.Failed -> {
            val words = Wording.forError(ev.code, ev.agentKind)
            val tail: SessionEffect = when {
                words != null -> Speak(words)
                ev.code == "E_CANCELLED" -> SessionEffect.Earcon(Earcon.SENT)
                else -> SessionEffect.Earcon(Earcon.ERROR)
            }
            endTurn(
                s,
                TurnSummary(t, transcript, words ?: ev.message, ev.code),
                listOf(CancelTurn(t, false), tail),
            )
        }
        is AdapterEvent.Acked, is AdapterEvent.Backend -> same(s)
    }
}

private fun summary(p: Phase.Answering, answer: String, outcome: String) =
    TurnSummary(p.turnId, p.transcript, answer, outcome)

private fun appendLine(current: String, add: String): String =
    if (current.isEmpty()) add else "$current $add"

private fun statusLine(ev: AdapterEvent.Status): String = when (ev.state) {
    TurnState.STARTED -> "Thinking"
    TurnState.TOOL -> ev.text ?: ev.tool?.let { "Using $it" } ?: "Working"
    TurnState.WAITING_DESKTOP -> "Waiting for the Mac's desktop"
    TurnState.SLOW -> "Still working"
    TurnState.UNKNOWN -> ev.text ?: "Working"
}
