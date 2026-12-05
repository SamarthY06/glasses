package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SdkInitGateTest {
    private val log = object : Logger {
        override fun d(tag: String, msg: String) = Unit
        override fun i(tag: String, msg: String) = Unit
        override fun w(tag: String, msg: String, t: Throwable?) = Unit
        override fun e(tag: String, msg: String, t: Throwable?) = Unit
    }

    @Test fun `callback arriving before background init initializes on the spot and is handled`() {
        var inits = 0
        val gate = SdkInitGate({ inits++; true }, log)
        assertEquals(SdkInit.PENDING, gate.state.value) // cold start: background init has not run yet
        var handled = false
        val result = gate.whenReady(false) { handled = true; true }
        assertTrue(result)
        assertTrue(handled)
        assertEquals(1, inits)
        assertEquals(SdkInit.READY, gate.state.value)
        gate.ensure() // the background init arriving later is a no-op
        assertEquals(1, inits)
    }

    @Test fun `failed init falls back and retries on the next call`() {
        val outcomes = ArrayDeque(listOf(false, true))
        val gate = SdkInitGate({ outcomes.removeFirst() }, log)
        assertFalse(gate.whenReady(false) { true })
        assertEquals(SdkInit.FAILED, gate.state.value)
        assertTrue(gate.whenReady(false) { true })
        assertEquals(SdkInit.READY, gate.state.value)
    }

    @Test fun `throwing init counts as failure`() {
        val gate = SdkInitGate({ error("no Meta AI app") }, log)
        assertFalse(gate.ensure())
        assertEquals(SdkInit.FAILED, gate.state.value)
    }

    @Test fun `only glasses VIEW intents are callback candidates`() {
        assertTrue(WearablesGateway.isDatCallbackCandidate("android.intent.action.VIEW", "glasses"))
        assertFalse(WearablesGateway.isDatCallbackCandidate("android.intent.action.MAIN", null))
        assertFalse(WearablesGateway.isDatCallbackCandidate("dev.openvalet.glasses.PAIR", null))
        assertFalse(WearablesGateway.isDatCallbackCandidate("android.intent.action.VIEW", "https"))
    }
}
