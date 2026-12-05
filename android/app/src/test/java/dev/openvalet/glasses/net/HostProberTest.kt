package dev.openvalet.glasses.net

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostProberTest {
    @Test fun `first host to answer wins, probes run in parallel`() = runTest {
        val delays = mapOf("a" to 800L, "b" to 200L, "c" to 500L)
        val start = currentTime
        val host = pickHost(listOf("a", "b", "c"), 7717) { h -> delay(delays.getValue(h)); true }
        assertEquals("b", host)
        assertEquals(200L, currentTime - start)
    }

    @Test fun `failing and slow hosts are skipped`() = runTest {
        val host = pickHost(listOf("slow", "bad", "ok"), 7717, timeoutMs = 1_000) { h ->
            when (h) {
                "slow" -> { delay(5_000); true }
                "bad" -> error("refused")
                else -> { delay(900); true }
            }
        }
        assertEquals("ok", host)
    }

    @Test fun `null when nobody answers within the timeout`() = runTest {
        val start = currentTime
        assertNull(pickHost(listOf("x", "y"), 7717, timeoutMs = 1_000) { delay(10_000); true })
        assertTrue(currentTime - start <= 1_000)
        assertNull(pickHost(listOf("x"), 7717) { false })
        assertNull(pickHost(emptyList(), 7717) { true })
    }
}
