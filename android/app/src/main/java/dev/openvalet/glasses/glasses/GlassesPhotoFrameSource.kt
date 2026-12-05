package dev.openvalet.glasses.glasses

import android.graphics.Bitmap
import com.meta.wearable.dat.camera.types.CaptureError
import com.meta.wearable.dat.camera.types.PhotoData
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSource
import dev.openvalet.glasses.core.FrameSourceKind
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A still photo from the glasses through `Stream.capturePhoto()` (works only while the stream is
 * active). [TIMEOUT_MS] overall; one retry when another capture is in flight.
 */
internal class GlassesPhotoFrameSource(
    private val camera: () -> GlassesCameraStream?,
    private val encoder: FrameEncoder,
    private val settings: StateFlow<GlassesSettings>,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val log: Logger,
) : FrameSource {
    override val kind: FrameSourceKind = FrameSourceKind.GLASSES_PHOTO

    override suspend fun capture(): EncodedFrame? = try {
        val requestedAt = clock.nowMs()
        val photo = withTimeoutOrNull(TIMEOUT_MS) { takePhoto() }
        if (photo == null) {
            null
        } else {
            val s = settings.value
            withContext(dispatchers.default) { encode(photo, s.maxEdge, s.jpegQuality, requestedAt) }
        }
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (t: Throwable) {
        log.w(TAG, "glasses photo failed", t)
        null
    }

    private suspend fun takePhoto(): PhotoData? {
        repeat(2) { attempt ->
            val cam = camera() ?: return null
            val result = cam.capturePhoto() ?: return null
            result.getOrNull()?.let { return it }
            val error = result.errorOrNull()
            if (error is CaptureError.CaptureInProgress && attempt == 0) {
                delay(RETRY_DELAY_MS)
            } else {
                log.w(TAG, "capturePhoto failed: ${error?.description}")
                return null
            }
        }
        return null
    }

    private fun encode(photo: PhotoData, maxEdge: Int, quality: Int, capturedAt: Long): EncodedFrame? {
        val bitmap: Bitmap = when (photo) {
            is PhotoData.Bitmap -> photo.bitmap
            is PhotoData.HEIC -> {
                val buf = photo.data.duplicate()
                val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                encoder.decodeSampled(bytes, maxEdge) ?: return null
            }
        }
        return try {
            encoder.encodeBitmap(bitmap, 0, maxEdge, quality, capturedAt, FrameSourceKind.GLASSES_PHOTO)
        } finally {
            if (photo is PhotoData.HEIC) bitmap.recycle()
        }
    }

    private companion object {
        const val TAG = "GlassesPhotoFrame"
        const val TIMEOUT_MS = 4_000L
        const val RETRY_DELAY_MS = 300L
    }
}
