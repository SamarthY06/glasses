package dev.openvalet.glasses.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BackoffTest {
    @Test fun `schedule without jitter`() {
        val b = Backoff(jitter = 0.0)
        val got = List(9) { b.next() }
        assertEquals(listOf(500L, 1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 30_000, 30_000), got)
    }

    @Test fun `reset starts over`() {
        val b = Backoff(jitter = 0.0)
        repeat(4) { b.next() }
        b.reset()
        assertEquals(0, b.attempts)
        assertEquals(500L, b.next())
    }

    @Test fun `jitter stays within 20 percent`() {
        val b = Backoff(random = Random(42))
        repeat(200) {
            val step = Backoff.DEFAULT_STEPS_MS[minOf(b.attempts, 6)]
            val d = b.next()
            assertTrue("$d vs $step", d >= (step * 0.8).toLong() && d <= (step * 1.2).toLong())
        }
    }
}
