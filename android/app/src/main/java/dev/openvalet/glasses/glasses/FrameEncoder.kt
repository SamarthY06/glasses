package dev.openvalet.glasses.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSourceKind
import java.io.ByteArrayOutputStream

/**
 * JPEG encoding for every frame source. CPU-bound and blocking: callers run it on
 * `dispatchers.default`, never on the main thread.
 */
class FrameEncoder {

    /** Encodes a leased NV21 stream frame, downscaled so the long edge is <= [maxEdge]. */
    fun encodeNv21(
        lease: FrameLease,
        maxEdge: Int,
        quality: Int,
        source: FrameSourceKind = FrameSourceKind.GLASSES_STREAM,
    ): EncodedFrame = encodeNv21(lease.nv21, lease.width, lease.height, maxEdge, quality, lease.meta.capturedAtMs, source)

    fun encodeNv21(
        nv21: ByteArray,
        width: Int,
        height: Int,
        maxEdge: Int,
        quality: Int,
        capturedAtMs: Long,
        source: FrameSourceKind,
    ): EncodedFrame {
        val (w, h) = FrameScaling.fit(width, height, maxEdge)
        val data = if (w == width && h == height) nv21 else FrameScaling.downscaleNv21(nv21, width, height, w, h)
        val image = YuvImage(data, ImageFormat.NV21, w, h, null)
        val out = ByteArrayOutputStream(w * h / 4)
        check(image.compressToJpeg(Rect(0, 0, w, h), quality.coerceIn(1, 100), out)) { "YuvImage.compressToJpeg failed" }
        return EncodedFrame(out.toByteArray(), w, h, capturedAtMs, source)
    }

    /** Rotates by [rotationDegrees], scales to [maxEdge] and encodes. Recycles intermediates, not [bitmap]. */
    fun encodeBitmap(
        bitmap: Bitmap,
        rotationDegrees: Int,
        maxEdge: Int,
        quality: Int,
        capturedAtMs: Long,
        source: FrameSourceKind,
    ): EncodedFrame {
        val rotated = (rotationDegrees % 360 + 360) % 360
        val srcW = if (rotated == 90 || rotated == 270) bitmap.height else bitmap.width
        val srcH = if (rotated == 90 || rotated == 270) bitmap.width else bitmap.height
        val (w, h) = FrameScaling.fit(srcW, srcH, maxEdge)
        val prepared = if (rotated == 0 && w == bitmap.width && h == bitmap.height) {
            bitmap
        } else {
            val m = Matrix()
            m.postRotate(rotated.toFloat())
            m.postScale(w.toFloat() / srcW, h.toFloat() / srcH)
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
        }
        try {
            val out = ByteArrayOutputStream(w * h / 4)
            check(prepared.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)) { "Bitmap.compress failed" }
            return EncodedFrame(out.toByteArray(), prepared.width, prepared.height, capturedAtMs, source)
        } finally {
            if (prepared !== bitmap) prepared.recycle()
        }
    }

    /**
     * Decodes compressed image bytes (JPEG or HEIC) with a power-of-two sample size close to
     * [maxEdge], or returns null if the bytes cannot be decoded.
     */
    fun decodeSampled(bytes: ByteArray, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = FrameScaling.inSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}
