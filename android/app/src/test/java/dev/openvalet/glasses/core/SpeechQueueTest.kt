package dev.openvalet.glasses.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechQueueTest {
    private var now = 0L
    private val q = SpeechQueue(nowMs = { now }, gapSkipMs = 2_000)

    @Test fun `hands out chunks in index order`() {
        q.add(1, "b")
        q.add(0, "a")
        assertEquals(SpeechItem(0, "a"), q.next())
        assertEquals(SpeechItem(1, "b"), q.next())
        assertNull(q.next())
        assertEquals(2, q.spokenThrough())
    }

    @Test fun `a missing index blocks until it arrives`() {
        q.add(1, "b")
        assertNull(q.next())
        q.add(0, "a")
        assertEquals(0, q.next()?.index)
        assertEquals(1, q.next()?.index)
    }

    @Test fun `a gap older than 2 s is skipped`() {
        q.add(1, "b")
        assertNull(q.next())
        assertEquals(2_000L, q.msUntilGapSkip())
        now = 1_999
        assertNull(q.next())
        now = 2_000
        assertEquals(SpeechItem(1, "b"), q.next())
        assertEquals(2, q.spokenThrough())
    }

    @Test fun `expected chunks that never arrive are skipped after the gap`() {
        q.add(0, "a")
        q.expect(2)
        assertEquals(0, q.next()?.index)
        assertNull(q.next())
        now = 2_500
        assertNull(q.next())
        assertEquals(2, q.spokenThrough())
        assertTrue(q.isEmpty())
    }

    @Test fun `duplicates and old indexes are ignored`() {
        q.add(0, "a")
        q.add(0, "again")
        assertEquals("a", q.next()?.text)
        q.add(0, "late")
        assertNull(q.next())
    }

    @Test fun `system lines fill in when no chunk is ready`() {
        q.addSystem("Still working on it.")
        q.add(0, "a")
        assertEquals(SpeechItem(0, "a"), q.next())
        assertEquals(SpeechItem(null, "Still working on it."), q.next())
    }

    @Test fun `requeueHead puts the interrupted item first`() {
        q.add(0, "a")
        q.add(1, "b")
        val a = q.next()!!
        q.requeueHead(a)
        assertEquals(0, q.spokenThrough())
        assertEquals(a, q.next())
        assertEquals(1, q.next()?.index)
    }

    @Test fun `paused queue hands out nothing`() {
        q.add(0, "a")
        q.paused = true
        assertNull(q.next())
        assertNull(q.msUntilGapSkip())
        q.paused = false
        assertEquals(0, q.next()?.index)
    }

    @Test fun `blank text is dropped and clear resets`() {
        q.add(0, " ")
        q.addSystem("")
        assertTrue(q.isEmpty())
        q.add(0, "a")
        q.clear()
        assertTrue(q.isEmpty())
        assertFalse(q.paused)
        assertEquals(0, q.spokenThrough())
    }
}
