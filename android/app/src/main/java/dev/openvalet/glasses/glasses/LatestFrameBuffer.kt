package dev.openvalet.glasses.glasses

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Metadata of the newest frame, readable without taking a lease. */
data class FrameMeta(
    val width: Int,
    val height: Int,
    val ptsUs: Long,
    /** Clock.nowMs() when the frame arrived (becomes EncodedFrame.capturedAtMs). */
    val capturedAtMs: Long,
    /** Clock.elapsedMs() when the frame arrived (freshness checks). */
    val receivedElapsedMs: Long,
    val sequence: Long,
    val layout: YuvDetected,
)

/**
 * Read access to one buffered frame. The NV21 bytes stay valid and unchanged until [close];
 * the writer never touches a leased slot.
 */
class FrameLease internal constructor(
    private val owner: LatestFrameBuffer,
    /** Tightly packed NV21; only the first `width*height*3/2` bytes are meaningful. */
    val nv21: ByteArray,
    val meta: FrameMeta,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    val width: Int get() = meta.width
    val height: Int get() = meta.height

    override fun close() {
        if (closed.compareAndSet(false, true)) owner.release()
    }
}

/**
 * Keeps only the newest glasses frame. A classic triple buffer: the single writer (the DAT
 * `videoStream` collector) fills its private back slot and publishes it with one atomic swap, so
 * it never waits for a reader; readers (one capture per turn, the diagnostics preview) swap the
 * published slot into the front slot under a small lock and read it while the writer keeps going.
 *
 * Pure JVM: no Android types, unit-tested directly.
 */
class LatestFrameBuffer {
    private class Slot {
        var data = ByteArray(0)
        var meta: FrameMeta? = null
    }

    private val slots = Array(3) { Slot() }

    /** Index of the published slot in bits 0..1, [FRESH] set when the reader has not taken it yet. */
    private val middle = AtomicInteger(1)

    /** Writer-owned slot index (single writer). */
    private var back = 0

    /** Reader-owned slot index, guarded by [readerLock]. */
    private var front = 2
    private var leases = 0
    private val readerLock = Any()
    private var sequence = 0L

    @Volatile
    private var latestMeta: FrameMeta? = null
    private val _frames = MutableStateFlow(0L)

    /** Sequence number of the newest published frame (0 = none yet). Lets readers await a new frame. */
    val frames: StateFlow<Long> = _frames.asStateFlow()

    /** Newest published frame's metadata, or null if none since construction or [clear]. */
    fun latest(): FrameMeta? = latestMeta

    /**
     * Copies one decoded frame into the back slot (converting to NV21) and publishes it.
     * Must be called from one writer at a time. [src]'s position is not changed.
     */
    fun write(
        src: ByteBuffer,
        width: Int,
        height: Int,
        ptsUs: Long,
        layout: YuvDetected,
        capturedAtMs: Long,
        receivedElapsedMs: Long,
    ) {
        val slot = slots[back]
        val needed = YuvLayout.tightSize(width, height)
        if (slot.data.size < needed) slot.data = ByteArray(needed)
        YuvLayout.copyToNv21(src, layout, width, height, slot.data)
        val meta = FrameMeta(width, height, ptsUs, capturedAtMs, receivedElapsedMs, ++sequence, layout)
        slot.meta = meta
        val previous = middle.getAndSet(back or FRESH)
        back = previous and INDEX_MASK
        latestMeta = meta
        _frames.value = meta.sequence
    }

    /**
     * Leases the newest frame, or null if no frame was ever written. While another lease is open
     * the reader keeps its current slot (that frame may be one behind the newest).
     */
    fun acquireLatest(): FrameLease? = synchronized(readerLock) {
        if (leases == 0 && (middle.get() and FRESH) != 0) {
            // Only the reader clears FRESH, so the slot we receive is a published one.
            val previous = middle.getAndSet(front)
            front = previous and INDEX_MASK
        }
        val slot = slots[front]
        val meta = slot.meta ?: return null
        leases++
        FrameLease(this, slot.data, meta)
    }

    /** Forgets the newest frame (stream stopped). Leased data stays valid. */
    fun clear() {
        latestMeta = null
        synchronized(readerLock) {
            if (leases == 0) slots[front].meta = null
        }
    }

    internal fun release() {
        synchronized(readerLock) { if (leases > 0) leases-- }
    }

    private companion object {
        const val INDEX_MASK = 0x3
        const val FRESH = 0x4
    }
}
