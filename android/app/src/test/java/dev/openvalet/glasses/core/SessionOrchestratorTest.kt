package dev.openvalet.glasses.core

import dev.openvalet.glasses.core.fakes.FakeAdapter
import dev.openvalet.glasses.core.fakes.FakeFrameSource
import dev.openvalet.glasses.core.fakes.FakeGlasses
import dev.openvalet.glasses.core.fakes.FakeRoute
import dev.openvalet.glasses.core.fakes.FakeSelector
import dev.openvalet.glasses.core.fakes.FakeSpeech
import dev.openvalet.glasses.core.fakes.FakeStt
import dev.openvalet.glasses.core.fakes.FakeTriggers
import dev.openvalet.glasses.core.fakes.SilentLogger
import dev.openvalet.glasses.core.fakes.TestClock
import dev.openvalet.glasses.core.fakes.TestDispatchers
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionOrchestratorTest {

    private class Rig(scope: TestScope) {
        val clock = TestClock(scope.testScheduler)
        val dispatchers = TestDispatchers(StandardTestDispatcher(scope.testScheduler))
        val source = FakeFrameSource(clock)
        val selector = FakeSelector(source)
        val stt = FakeStt()
        val route = FakeRoute()
        val speech = FakeSpeech(clock)
        val adapter = FakeAdapter(clock)
        val triggers = FakeTriggers()
        val settings = MutableStateFlow(GlassesSettings())
        private var n = 0
        val orch = SessionOrchestrator(
            SessionDeps(selector, stt, route, speech, adapter, FakeGlasses(), listOf(triggers)),
            settings, dispatchers, clock, SilentLogger,
            newTurnId = { "turn-${++n}-0000" },
        )
        val phase: Phase get() = orch.state.value.phase
    }

    private fun TestScope.rig(): Rig = Rig(this).also {
        it.orch.start(backgroundScope)
        runCurrent()
    }

    /** Press, let STT start, say [text] at t+[speakMs]. Returns the turn id. */
    private fun TestScope.ask(r: Rig, text: String = "what is this", speakMs: Long = 1_000): String {
        r.triggers.fire(TriggerKind.PRESS)
        runCurrent()
        val id = r.phase.turnId!!
        advanceTimeBy(speakMs)
        r.stt.final(text)
        runCurrent()
        return id
    }

    @Test fun `starts Ready when the link is connected`() = runTest {
        val r = rig()
        assertEquals(Phase.Ready, r.phase)
    }

    @Test fun `ask is sent at STT final while the slow upload is still running`() = runTest {
        val r = rig()
        r.adapter.uploadDelayMs = 5_000
        val pressedAt = testScheduler.currentTime
        val id = ask(r, speakMs = 1_000)
        assertEquals(1, r.adapter.asks.size)
        val (at, req) = r.adapter.asks.single()
        assertTrue("ask at ${at - pressedAt}", at - pressedAt <= 1_001)
        assertTrue(req.hasFrame)
        assertTrue(r.adapter.uploads.isEmpty())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(id, r.adapter.uploads.single().second)
        assertTrue(r.route.closed >= 1)
    }

    @Test fun `interrupt while the upload is suspended cancels the turn at once`() = runTest {
        val r = rig()
        r.adapter.uploadDelayMs = 60_000
        r.triggers.fire(TriggerKind.PRESS)
        runCurrent()
        val id = r.phase.turnId!!
        advanceTimeBy(500)
        r.triggers.fire(TriggerKind.INTERRUPT)
        runCurrent()
        assertEquals(Phase.Ready, r.phase)
        assertEquals(listOf(id), r.adapter.uploadsCancelled)
        assertFalse(r.stt.active)
        assertEquals(r.route.acquired, r.route.closed)
    }

    @Test fun `has_frame follows the selector`() = runTest {
        val r = rig()
        r.selector.source = null
        ask(r)
        assertFalse(r.adapter.asks.single().second.hasFrame)
        assertEquals(0, r.source.captures)
    }

    @Test fun `failed capture before the ask clears has_frame`() = runTest {
        val r = rig()
        r.source.result = false
        ask(r)
        assertFalse(r.adapter.asks.single().second.hasFrame)
    }

    @Test fun `speak chunks are spoken in order while the answer streams`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Speak(id, 1, "Second.", SpeakSource.ANSWER))
        r.adapter.emit(AdapterEvent.Speak(id, 0, "First.", SpeakSource.ANSWER))
        runCurrent()
        advanceTimeBy(1_001)
        assertEquals(listOf("First."), r.speech.spoken)
        advanceTimeBy(1_000)
        assertEquals(listOf("First.", "Second."), r.speech.spoken)
        assertTrue(r.phase is Phase.Answering)
        r.adapter.emit(AdapterEvent.Reply(id, "First. Second.", 2, false))
        runCurrent()
        assertEquals(Phase.Ready, r.phase)
        assertEquals(listOf(id), r.adapter.consumed)
        assertEquals("answered", r.orch.state.value.lastTurn?.outcome)
    }

    @Test fun `reply waits until the last chunk has been spoken`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Speak(id, 0, "Only.", SpeakSource.ANSWER))
        r.adapter.emit(AdapterEvent.Reply(id, "Only.", 1, false))
        runCurrent()
        assertTrue((r.phase as Phase.Answering).replied)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(Phase.Ready, r.phase)
    }

    @Test fun `confirm cuts the current chunk, asks, hears yes and resumes`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Speak(id, 0, "Drafting the email.", SpeakSource.ANSWER))
        runCurrent()
        advanceTimeBy(300)
        r.adapter.emit(
            AdapterEvent.Confirm(id, "q1", "Send it to Bob?", "Send email", "bob", 9_800, testScheduler.currentTime),
        )
        runCurrent()
        assertTrue(r.phase is Phase.Confirming)
        assertEquals(listOf("Drafting the email."), r.speech.cut)
        // Prompt spoken (1 s), then the listen earcon and a second STT session.
        advanceTimeBy(1_001)
        assertEquals("Send it to Bob?", r.speech.spoken.last())
        assertEquals(Earcon.LISTEN, r.speech.earcons.last())
        assertTrue(r.stt.active)
        r.adapter.emit(AdapterEvent.Speak(id, 1, "Waiting.", SpeakSource.ANSWER))
        runCurrent()
        assertEquals(0, r.speech.started.count { it.second == "Waiting." })
        r.stt.final("yes go ahead")
        runCurrent()
        assertEquals(Triple("q1", "yes go ahead", null), r.adapter.answers.single())
        assertTrue(r.phase is Phase.Answering)
        advanceTimeBy(2_001)
        assertEquals(listOf("Send it to Bob?", "Drafting the email.", "Waiting."), r.speech.spoken)
    }

    @Test fun `silence during a confirm answers no and says so`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Confirm(id, "q1", "Delete it?", "Delete", "file", 9_800, testScheduler.currentTime))
        runCurrent()
        advanceTimeBy(9_800 - 1_500 + 1_100)
        runCurrent()
        assertTrue(r.stt.finishes >= 1)
        assertEquals(Triple("q1", null, false), r.adapter.answers.single())
        advanceTimeBy(1_001)
        assertTrue(Wording.WONT_DO_IT in r.speech.spoken)
    }

    @Test fun `screen Yes wins over listening`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Confirm(id, "q1", "Send?", "Send", "x", 9_800, testScheduler.currentTime))
        runCurrent()
        r.orch.send(SessionEvent.AnswerTapped(true))
        runCurrent()
        assertEquals(Triple("q1", null, true), r.adapter.answers.single())
        advanceTimeBy(20_000)
        assertEquals(1, r.adapter.answers.size)
    }

    @Test fun `reply with zero chunks speaks its text`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Reply(id, "It is olive oil.", 0, false))
        runCurrent()
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf("It is olive oil."), r.speech.spoken)
        assertEquals(Phase.Ready, r.phase)
    }

    @Test fun `reply timeout cancels and apologises`() = runTest {
        val r = rig()
        val id = ask(r)
        advanceTimeBy(305_001)
        runCurrent()
        assertEquals(listOf(id), r.adapter.cancels)
        assertEquals(Phase.Ready, r.phase)
        advanceTimeBy(1_001)
        assertEquals(listOf(Wording.NO_ANSWER), r.speech.spoken)
    }

    @Test fun `ask failure says the Mac is unreachable`() = runTest {
        val r = rig()
        r.adapter.unavailable()
        ask(r)
        assertEquals(Phase.Ready, r.phase)
        advanceTimeBy(1_001)
        assertEquals(listOf(Wording.CANT_REACH_MAC), r.speech.spoken)
    }

    @Test fun `adapter error ends the turn with its wording`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Failed(id, "E_BACKEND_OFFLINE", "down", true, null))
        runCurrent()
        assertEquals(Phase.Ready, r.phase)
        assertEquals(listOf(id), r.adapter.consumed)
        advanceTimeBy(1_001)
        assertEquals(listOf("OpenValet isn't running on your Mac."), r.speech.spoken)
    }

    @Test fun `empty transcript plays the error earcon and sends nothing`() = runTest {
        val r = rig()
        ask(r, text = "")
        assertTrue(r.adapter.asks.isEmpty())
        assertEquals(Earcon.ERROR, r.speech.earcons.last())
        assertEquals(Phase.Ready, r.phase)
    }

    @Test fun `RELEASE asks the recognizer to finish`() = runTest {
        val r = rig()
        r.triggers.fire(TriggerKind.PRESS)
        runCurrent()
        r.triggers.fire(TriggerKind.RELEASE)
        runCurrent()
        assertEquals(1, r.stt.finishes)
    }

    @Test fun `barge-in cancels the old turn and starts a new one`() = runTest {
        val r = rig()
        val first = ask(r)
        r.triggers.fire(TriggerKind.PRESS)
        runCurrent()
        assertEquals(listOf(first), r.adapter.cancels)
        val second = r.phase.turnId!!
        assertTrue(second != first)
        assertTrue(r.stt.active)
    }

    @Test fun `settings change applies to the next turn`() = runTest {
        val r = rig()
        r.triggers.fire(TriggerKind.PRESS)
        runCurrent()
        r.settings.value = GlassesSettings(language = "de-DE")
        runCurrent()
        r.stt.final("hallo")
        runCurrent()
        assertEquals("en-US", r.adapter.asks.last().second.languageTag)
        assertEquals("en-US", r.stt.listens.last().first)
        r.adapter.emit(AdapterEvent.Reply(r.adapter.asks.last().second.turnId, "", 0, false))
        runCurrent()
        ask(r, "wie spät")
        assertEquals("de-DE", r.adapter.asks.last().second.languageTag)
        assertEquals("de-DE", r.stt.listens.last().first)
    }

    @Test fun `stale adapter events do not disturb the current turn`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Speak("old-turn-000", 0, "Old.", SpeakSource.ANSWER))
        r.adapter.emit(AdapterEvent.Reply("old-turn-000", "Old.", 1, false))
        runCurrent()
        advanceTimeBy(3_000)
        assertTrue(r.speech.spoken.isEmpty())
        assertEquals(id, r.phase.turnId)
        assertEquals(listOf("old-turn-000"), r.adapter.consumed)
    }

    @Test fun `stop cancels the open turn`() = runTest {
        val r = rig()
        val id = ask(r)
        r.orch.stop()
        runCurrent()
        assertEquals(Phase.Off, r.phase)
        assertEquals(listOf(id), r.adapter.cancels)
    }

    @Test fun `timelines record the turn`() = runTest {
        val r = rig()
        val id = ask(r)
        r.adapter.emit(AdapterEvent.Acked(id, false))
        r.adapter.emit(AdapterEvent.Status(id, TurnState.STARTED, null, null))
        runCurrent()
        val t = r.orch.timelines.value.first()
        assertEquals(id, t.turnId)
        assertTrue(TurnMark.STT_FINAL in t.offsetsMs)
        assertTrue(TurnMark.ASK_SENT in t.offsetsMs)
        assertTrue(TurnMark.ACKED in t.offsetsMs)
        assertTrue(TurnMark.STARTED in t.offsetsMs)
    }
}
