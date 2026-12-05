package dev.openvalet.glasses.ui

import dev.openvalet.glasses.core.Phase
import dev.openvalet.glasses.core.TriggerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TalkGestureTest {
    private val answering = Phase.Answering("t", "q")
    private val confirming = Phase.Confirming("t", "q", "q1", "ok?")

    @Test fun `press starts a turn only when idle`() {
        assertEquals(TriggerKind.PRESS, TalkGesture.onDown(Phase.Ready))
        assertEquals(TriggerKind.PRESS, TalkGesture.onDown(Phase.Idle))
        assertNull(TalkGesture.onDown(answering))
        assertNull(TalkGesture.onDown(Phase.Listening("t")))
    }

    @Test fun `hold releases, tap keeps listening`() {
        assertEquals(TriggerKind.RELEASE, TalkGesture.onUp(Phase.Ready, 1_200))
        assertNull(TalkGesture.onUp(Phase.Ready, 150))
    }

    @Test fun `tap while listening finishes, while answering interrupts, while confirming listens again`() {
        assertEquals(TriggerKind.TOGGLE, TalkGesture.onUp(Phase.Listening("t"), 100))
        assertEquals(TriggerKind.INTERRUPT, TalkGesture.onUp(answering, 100))
        assertEquals(TriggerKind.PRESS, TalkGesture.onUp(confirming, 100))
        assertNull(TalkGesture.onUp(Phase.Off, 100))
    }
}
