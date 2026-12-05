package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.settings.YuvOverride
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestFrameBufferTest {
    private val w = 4
    private val h = 2
    private val layout = YuvLayout.detect(12, w, h, YuvOverride.NV21)!!

    private fun frame(fill: Int) = ByteBuffer.wrap(ByteArray(12) { fill.toByte() })

    private fun LatestFrameBuffer.put(fill: Int, at: Long = fill.toLong()) =
        write(frame(fill), w, h, at * 1000, layout, 1_000 + at, at)

    @Test
    fun emptyBufferHasNoFrame() {
        val b = LatestFrameBuffer()
        assertNull(b.acquireLatest())
        assertNull(b.latest())
        assertEquals(0L, b.frames.value)
    }

    @Test
    fun returnsNewestFrame() {
        val b = LatestFrameBuffer()
        b.put(1)
        b.put(2)
        b.put(3)
        b.acquireLatest()!!.use { lease ->
            assertEquals(3.toByte(), lease.nv21[0])
            assertEquals(3L, lease.meta.sequence)
            assertEquals(1_003L, lease.meta.capturedAtMs)
            assertEquals(3L, lease.meta.receivedElapsedMs)
        }
        assertEquals(3L, b.frames.value)
        assertEquals(3L, b.latest()!!.sequence)
    }

    @Test
    fun leasedFrameIsNotOverwrittenByWriter() {
        val b = LatestFrameBuffer()
        b.put(1)
        val lease = b.acquireLatest()!!
        repeat(10) { b.put(10 + it) }
        assertTrue(lease.nv21.take(12).all { it == 1.toByte() })
        lease.close()
        b.acquireLatest()!!.use { assertEquals(19.toByte(), it.nv21[0]) }
    }

    @Test
    fun secondLeaseWhileFirstOpenKeepsSameSlot() {
        val b = LatestFrameBuffer()
        b.put(1)
        val first = b.acquireLatest()!!
        b.put(2)
        val second = b.acquireLatest()!!
        assertEquals(1.toByte(), second.nv21[0])
        first.close()
        second.close()
        b.acquireLatest()!!.use { assertEquals(2.toByte(), it.nv21[0]) }
    }

    @Test
    fun closeIsIdempotent() {
        val b = LatestFrameBuffer()
        b.put(1)
        val lease = b.acquireLatest()!!
        lease.close()
        lease.close()
        b.put(2)
        b.acquireLatest()!!.use { assertEquals(2.toByte(), it.nv21[0]) }
    }

    @Test
    fun repeatedAcquireWithoutNewFrameReturnsSameFrame() {
        val b = LatestFrameBuffer()
        b.put(5)
        b.acquireLatest()!!.use { assertEquals(5.toByte(), it.nv21[0]) }
        b.acquireLatest()!!.use { assertEquals(5.toByte(), it.nv21[0]) }
    }

    @Test
    fun clearForgetsMeta() {
        val b = LatestFrameBuffer()
        b.put(1)
        b.acquireLatest()!!.close()
        b.clear()
        assertNull(b.latest())
        assertNull(b.acquireLatest())
    }

    @Test
    fun resizesSlotsWhenFrameGrows() {
        val b = LatestFrameBuffer()
        b.put(1)
        val big = YuvLayout.detect(8 * 4 * 3 / 2, 8, 4, YuvOverride.NV21)!!
        b.write(ByteBuffer.wrap(ByteArray(48) { 7 }), 8, 4, 0, big, 0, 0)
        b.acquireLatest()!!.use {
            assertEquals(8, it.width)
            assertEquals(4, it.height)
            assertTrue(it.nv21.size >= 48)
        }
    }

    @Test
    fun concurrentWriterNeverTearsAFrame() {
        val b = LatestFrameBuffer()
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<String?>(null)
        val writer = thread {
            var i = 0
            while (!stop.get()) {
                b.put((i++ % 100) + 1)
            }
        }
        val deadline = System.currentTimeMillis() + 500
        var reads = 0
        while (System.currentTimeMillis() < deadline) {
            b.acquireLatest()?.use { lease ->
                val first = lease.nv21[0]
                if (lease.nv21.take(12).any { it != first }) failure.set("torn frame")
                reads++
            }
        }
        stop.set(true)
        writer.join()
        assertNull(failure.get())
        assertTrue(reads > 0)
        assertNotNull(b.latest())
    }
}
