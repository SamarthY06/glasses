package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSource
import dev.openvalet.glasses.core.FrameSourceKind
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The newest buffered glasses stream frame as JPEG. Refuses frames older than [MAX_AGE_MS]; if the
 * newest is too old it waits up to [WAIT_FOR_FRAME_MS] for the next one.
 */
internal class GlassesStreamFrameSource(
    private val buffer: LatestFrameBuffer,
    private val encoder: FrameEncoder,
    private val settings: StateFlow<GlassesSettings>,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val log: Logger,
) : FrameSource {
    override val kind: FrameSourceKind = FrameSourceKind.GLASSES_STREAM

    /** Non-blocking freshness check used by the selector. */
    fun hasFreshFrame(): Boolean = isFresh(buffer.latest())

    override suspend fun capture(): EncodedFrame? = try {
        if (!hasFreshFrame()) {
            val seen = buffer.frames.value
            withTimeoutOrNull(WAIT_FOR_FRAME_MS) { buffer.frames.first { it > seen } }
        }
        val s = settings.value
        withContext(dispatchers.default) {
            buffer.acquireLatest()?.use { lease ->
                if (isFresh(lease.meta)) encoder.encodeNv21(lease, s.maxEdge, s.jpegQuality) else null
            }
        }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (t: Throwable) {
        log.w(TAG, "stream frame capture failed", t)
        null
    }

    private fun isFresh(meta: FrameMeta?): Boolean =
        meta != null && clock.elapsedMs() - meta.receivedElapsedMs <= MAX_AGE_MS

    companion object {
        const val MAX_AGE_MS = 1_500L
        const val WAIT_FOR_FRAME_MS = 500L
        private const val TAG = "GlassesStreamFrame"
    }
}
