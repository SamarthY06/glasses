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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** One test per row of PLAN §6.4.1, plus stale-turn and barge-in cases. */
class ReducerTest {
    private val cfg = SessionConfig(replyTimeoutMs = 305_000, confirmMarginMs = 1_500, speakNarration = true)
    private val connected = LinkStatus.Connected("0.1.0", BackendInfo(BackendState.ONLINE, null, "1.3"), 300_000, 10_000)
    private var nextId = 0
    private val ids: () -> String = { "turn-${++nextId}" }

    private fun state(phase: Phase, link: LinkStatus = connected) = SessionState(phase = phase, link = link)
    private fun go(s: SessionState, e: SessionEvent, c: SessionConfig = cfg) = reduce(s, e, c, ids)
    private fun trig(k: TriggerKind, at: Long = 0) = SessionEvent.Triggered(Trigger(k, TriggerOrigin.SCREEN), at)
    private fun ad(e: AdapterEvent) = SessionEvent.Adapter(e)

    private val T = "turn-0"
    private val answering = Phase.Answering(T, "what is this")
    private val confirming = Phase.Confirming(T, "send it", "q1", "Send it?", listenUntilMs = 10_000)

    @Test fun `Off + Start goes Ready when connected`() {
        val t = go(state(Phase.Off), SessionEvent.Start)
        assertEquals(Phase.Ready, t.state.phase)
        assertTrue(t.effects.isEmpty())
    }

    @Test fun `Off + Start goes Idle when not connected`() {
        assertEquals(Phase.Idle, go(state(Phase.Off, LinkStatus.Connecting), SessionEvent.Start).state.phase)
    }

    @Test fun `Off ignores triggers`() {
        val t = go(state(Phase.Off), trig(TriggerKind.PRESS))
        assertEquals(Phase.Off, t.state.phase)
        assertTrue(t.effects.isEmpty())
    }

    @Test fun `Ready + PRESS begins a turn`() {
        val t = go(state(Phase.Ready), trig(TriggerKind.PRESS))
        assertEquals(Phase.Listening("turn-1"), t.state.phase)
        assertEquals(listOf(BeginTurn("turn-1")), t.effects)
    }

    @Test fun `Idle + TOGGLE begins a turn`() {
        val t = go(state(Phase.Idle, LinkStatus.Connecting), trig(TriggerKind.TOGGLE))
        assertEquals(listOf(BeginTurn("turn-1")), t.effects)
    }

    @Test fun `Ready ignores RELEASE and INTERRUPT`() {
        assertTrue(go(state(Phase.Ready), trig(TriggerKind.RELEASE)).effects.isEmpty())
        assertTrue(go(state(Phase.Ready), trig(TriggerKind.INTERRUPT)).effects.isEmpty())
    }

    @Test fun `Listening + RouteReady plays the listen earcon`() {
        val t = go(state(Phase.Listening(T)), SessionEvent.RouteReady(T, InputRouteKind.GLASSES_SCO))
        assertEquals(listOf(SessionEffect.Earcon(Earcon.LISTEN)), t.effects)
    }

    @Test fun `Listening + RELEASE or TOGGLE finishes listening`() {
        assertEquals(listOf(FinishListening(T)), go(state(Phase.Listening(T)), trig(TriggerKind.RELEASE)).effects)
        assertEquals(listOf(FinishListening(T)), go(state(Phase.Listening(T)), trig(TriggerKind.TOGGLE)).effects)
    }

    @Test fun `Listening + empty final ends the turn with an error earcon`() {
        val t = go(state(Phase.Listening(T)), SessionEvent.SttFinal(T, "  ", null))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(listOf(CancelTurn(T, false), SessionEffect.Earcon(Earcon.ERROR)), t.effects)
    }

    @Test fun `Listening + SttFailed ends the turn with an error earcon`() {
        val t = go(state(Phase.Listening(T)), SessionEvent.SttFailed(T, SttErrorKind.NETWORK))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(listOf(CancelTurn(T, false), SessionEffect.Earcon(Earcon.ERROR)), t.effects)
    }

    @Test fun `Listening + final text sends the ask and starts the reply timer`() {
        val t = go(state(Phase.Listening(T)), SessionEvent.SttFinal(T, " what is this ", 0.9f))
        assertEquals(Phase.Answering(T, "what is this"), t.state.phase)
        assertEquals(listOf(SendAsk(T, "what is this", 0.9f), StartReplyTimer(T, 305_000)), t.effects)
    }

    @Test fun `ask text is capped at 2000 chars`() {
        val t = go(state(Phase.Listening(T)), SessionEvent.SttFinal(T, "a".repeat(2500), null))
        assertEquals(2000, (t.effects[0] as SendAsk).text.length)
    }

    @Test fun `Listening + INTERRUPT cancels locally`() {
        val t = go(state(Phase.Listening(T)), trig(TriggerKind.INTERRUPT))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(listOf(CancelTurn(T, false)), t.effects)
    }

    @Test fun `Listening + partial updates the transcript`() {
        assertEquals("what", go(state(Phase.Listening(T)), SessionEvent.SttPartial(T, "what")).state.partial)
    }

    @Test fun `Answering + AskFailed says the Mac is unreachable`() {
        val t = go(state(answering), SessionEvent.AskFailed(T, "down"))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(listOf(CancelTurn(T, false), Speak(Wording.CANT_REACH_MAC)), t.effects)
    }

    @Test fun `Answering + Speak enqueues speech`() {
        val t = go(state(answering), ad(AdapterEvent.Speak(T, 0, "Hello.", SpeakSource.ANSWER)))
        assertEquals(listOf(EnqueueSpeech(T, 0, "Hello.")), t.effects)
        assertEquals("Hello.", t.state.spokenText)
    }

    @Test fun `Confirming + Speak enqueues speech too`() {
        val t = go(state(confirming), ad(AdapterEvent.Speak(T, 2, "More.", SpeakSource.ANSWER)))
        assertEquals(listOf(EnqueueSpeech(T, 2, "More.")), t.effects)
    }

    @Test fun `narration is dropped when speakNarration is off`() {
        val ev = ad(AdapterEvent.Speak(T, 0, "Looking at the photo.", SpeakSource.NARRATION))
        assertTrue(go(state(answering), ev, cfg.copy(speakNarration = false)).effects.isEmpty())
        assertEquals(listOf(EnqueueSpeech(T, 0, "Looking at the photo.")), go(state(answering), ev).effects)
    }

    @Test fun `Answering + slow status says still working`() {
        val t = go(state(answering), ad(AdapterEvent.Status(T, TurnState.SLOW, null, null)))
        assertEquals(listOf(Speak(Wording.STILL_WORKING)), t.effects)
    }

    @Test fun `Answering + other status only updates the status line`() {
        val t = go(state(answering), ad(AdapterEvent.Status(T, TurnState.TOOL, "Read", "Looking at the photo")))
        assertTrue(t.effects.isEmpty())
        assertEquals("Looking at the photo", t.state.statusLine)
    }

    @Test fun `Answering + Confirm listens with the margin`() {
        val ev = AdapterEvent.Confirm(T, "q1", "Send it?", "Send email", "bob", 9_800, receivedAtMs = 1_000)
        val t = go(state(answering), ad(ev))
        assertEquals(Phase.Confirming(T, "what is this", "q1", "Send it?", listenUntilMs = 1_000 + 8_300), t.state.phase)
        assertEquals(listOf(ListenForConfirm(T, "q1", "Send it?", 8_300)), t.effects)
    }

    @Test fun `Confirm with too little time listens for 0 ms`() {
        val ev = AdapterEvent.Confirm(T, "q1", "Send it?", "", "", 1_000, receivedAtMs = 0)
        assertEquals(listOf(ListenForConfirm(T, "q1", "Send it?", 0)), go(state(answering), ad(ev)).effects)
    }

    @Test fun `Confirming + heard text sends the answer`() {
        val t = go(state(confirming), SessionEvent.ConfirmHeard(T, "q1", "yes go ahead"))
        assertEquals(Phase.Answering(T, "send it"), t.state.phase)
        assertEquals(listOf(SendAnswer(T, "q1", "yes go ahead", null)), t.effects)
    }

    @Test fun `Confirming + silence answers no and says so`() {
        val t = go(state(confirming), SessionEvent.ConfirmSilent(T, "q1"))
        assertEquals(Phase.Answering(T, "send it"), t.state.phase)
        assertEquals(listOf(SendAnswer(T, "q1", null, false), Speak(Wording.WONT_DO_IT)), t.effects)
    }

    @Test fun `Confirming + tap wins and stops listening`() {
        val t = go(state(confirming), SessionEvent.AnswerTapped(true))
        assertEquals(listOf(StopConfirmListening(T), SendAnswer(T, "q1", null, true)), t.effects)
    }

    @Test fun `Confirming + PRESS listens again for the remaining time`() {
        val t = go(state(confirming), trig(TriggerKind.PRESS, at = 4_000))
        assertEquals(Phase.Confirming::class, t.state.phase::class)
        assertEquals(listOf(ListenForConfirm(T, "q1", "", 6_000)), t.effects)
    }

    @Test fun `Confirming + PRESS after the deadline does nothing`() {
        assertTrue(go(state(confirming), trig(TriggerKind.TOGGLE, at = 11_000)).effects.isEmpty())
    }

    @Test fun `Confirming + confirm_closed expired stops listening and explains`() {
        val t = go(state(confirming), ad(AdapterEvent.ConfirmClosed(T, "q1", "expired")))
        assertEquals(Phase.Answering(T, "send it"), t.state.phase)
        assertEquals(listOf(StopConfirmListening(T), Speak(Wording.CONFIRM_EXPIRED)), t.effects)
    }

    @Test fun `Confirming + confirm_closed approved just stops listening`() {
        val t = go(state(confirming), ad(AdapterEvent.ConfirmClosed(T, "q1", "approved")))
        assertEquals(listOf(StopConfirmListening(T)), t.effects)
    }

    @Test fun `Answering + confirm_closed expired explains`() {
        val t = go(state(answering), ad(AdapterEvent.ConfirmClosed(T, "q1", "expired")))
        assertEquals(listOf(Speak(Wording.CONFIRM_EXPIRED)), t.effects)
        assertTrue(go(state(answering), ad(AdapterEvent.ConfirmClosed(T, "q1", "denied"))).effects.isEmpty())
    }

    @Test fun `Answering + Reply expects chunks`() {
        val t = go(state(answering), ad(AdapterEvent.Reply(T, "It is oil.", 2, false)))
        assertEquals(Phase.Answering(T, "what is this", replied = true), t.state.phase)
        assertEquals(listOf(ExpectChunks(T, 2, "It is oil.")), t.effects)
    }

    @Test fun `Confirming + interrupted Reply stops listening and plays error`() {
        val t = go(state(confirming), ad(AdapterEvent.Reply(T, "", 0, true)))
        assertEquals(
            listOf(StopConfirmListening(T), ExpectChunks(T, 0, ""), SessionEffect.Earcon(Earcon.ERROR)),
            t.effects,
        )
    }

    @Test fun `replied + SpeechDrained returns to Ready with the last turn`() {
        val s = state(Phase.Answering(T, "q", replied = true)).copy(spokenText = "It is oil.")
        val t = go(s, SessionEvent.SpeechDrained(T))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(TurnSummary(T, "q", "It is oil.", "answered"), t.state.lastTurn)
    }

    @Test fun `SpeechDrained before reply is ignored`() {
        assertEquals(answering, go(state(answering), SessionEvent.SpeechDrained(T)).state.phase)
    }

    @Test fun `Failed speaks the wording`() {
        val t = go(state(answering), ad(AdapterEvent.Failed(T, "E_BACKEND_OFFLINE", "x", true, null)))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(listOf(CancelTurn(T, false), Speak("OpenValet isn't running on your Mac.")), t.effects)
    }

    @Test fun `Failed without wording plays the error earcon`() {
        val t = go(state(confirming), ad(AdapterEvent.Failed(T, "E_INTERNAL", "bug", true, null)))
        assertEquals(listOf(CancelTurn(T, false), SessionEffect.Earcon(Earcon.ERROR)), t.effects)
    }

    @Test fun `agent error uses the agent kind`() {
        val t = go(state(answering), ad(AdapterEvent.Failed(T, "E_AGENT", "rl", true, "rate_limit")))
        assertEquals(Speak("Claude is rate limited right now."), t.effects[1])
    }

    @Test fun `ReplyTimeout cancels and says no answer`() {
        val t = go(state(answering), SessionEvent.ReplyTimeout(T))
        assertEquals(listOf(CancelTurn(T, true), Speak(Wording.NO_ANSWER)), t.effects)
        val c = go(state(confirming), SessionEvent.ReplyTimeout(T))
        assertEquals(listOf(CancelTurn(T, true), Speak(Wording.NO_ANSWER)), c.effects)
    }

    @Test fun `INTERRUPT while answering cancels at the adapter`() {
        val t = go(state(answering), trig(TriggerKind.INTERRUPT))
        assertEquals(Phase.Ready, t.state.phase)
        assertEquals(listOf(CancelTurn(T, true), SessionEffect.Earcon(Earcon.SENT)), t.effects)
        assertEquals(listOf(CancelTurn(T, true), SessionEffect.Earcon(Earcon.SENT)), go(state(confirming), trig(TriggerKind.INTERRUPT)).effects)
    }

    @Test fun `PRESS while answering barges in`() {
        val t = go(state(answering), trig(TriggerKind.PRESS))
        assertEquals(Phase.Listening("turn-1"), t.state.phase)
        assertEquals(listOf(CancelTurn(T, true), BeginTurn("turn-1")), t.effects)
    }

    @Test fun `glasses dropping while listening keeps listening`() {
        val t = go(state(Phase.Listening(T)), SessionEvent.GlassesChanged(GlassesStatus.NoDevice))
        assertEquals(Phase.Listening(T), t.state.phase)
        assertEquals(GlassesStatus.NoDevice, t.state.glasses)
        assertTrue(t.effects.isEmpty())
    }

    @Test fun `adapter events for another turn are ignored`() {
        val other = ad(AdapterEvent.Speak("other-turn", 0, "Hi.", SpeakSource.ANSWER))
        val t = go(state(answering), other)
        assertEquals(answering, t.state.phase)
        assertTrue(t.effects.isEmpty())
        assertTrue(go(state(Phase.Ready), ad(AdapterEvent.Reply("old", "x", 1, false))).effects.isEmpty())
        assertTrue(go(state(answering), SessionEvent.SttFinal("other", "x", null)).effects.isEmpty())
    }

    @Test fun `link loss goes Idle and speaks once per minute`() {
        val lost = LinkStatus.Disconnected(DisconnectReason.NETWORK, 500)
        val t1 = go(state(Phase.Ready), SessionEvent.LinkChanged(lost, atMs = 100_000))
        assertEquals(Phase.Idle, t1.state.phase)
        assertEquals(listOf(Speak(Wording.LOST_CONNECTION)), t1.effects)
        val back = go(t1.state, SessionEvent.LinkChanged(connected, atMs = 110_000))
        assertEquals(Phase.Ready, back.state.phase)
        val t2 = go(back.state, SessionEvent.LinkChanged(lost, atMs = 120_000))
        assertTrue(t2.effects.isEmpty())
        val t3 = go(go(t2.state, SessionEvent.LinkChanged(connected, 150_000)).state, SessionEvent.LinkChanged(lost, 170_001))
        assertEquals(listOf(Speak(Wording.LOST_CONNECTION)), t3.effects)
    }

    @Test fun `link change during a turn keeps the phase`() {
        val t = go(state(answering), SessionEvent.LinkChanged(LinkStatus.Connecting, 0))
        assertEquals(answering, t.state.phase)
    }

    @Test fun `link change while Off is silent`() {
        val t = go(state(Phase.Off), SessionEvent.LinkChanged(LinkStatus.Disconnected(DisconnectReason.NETWORK, 1), 0))
        assertTrue(t.effects.isEmpty())
        assertEquals(Phase.Off, t.state.phase)
    }

    @Test fun `ResetRequested when idle sends reset and confirms`() {
        val t = go(state(Phase.Ready), SessionEvent.ResetRequested(false))
        assertEquals(listOf(SendReset(false), Speak(Wording.STARTING_FRESH)), t.effects)
        assertTrue(go(state(answering), SessionEvent.ResetRequested(true)).effects.isEmpty())
    }

    @Test fun `Stop cancels the open turn`() {
        val t = go(state(answering), SessionEvent.Stop)
        assertEquals(Phase.Off, t.state.phase)
        assertEquals(listOf(CancelTurn(T, true)), t.effects)
        assertTrue(go(state(Phase.Ready), SessionEvent.Stop).effects.isEmpty())
    }

    @Test fun `backend event updates the connected link`() {
        val info = BackendInfo(BackendState.OFFLINE, "gone", null)
        val t = go(state(Phase.Ready), ad(AdapterEvent.Backend(info)))
        assertEquals(info, (t.state.link as LinkStatus.Connected).backend)
    }
}
