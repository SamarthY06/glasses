package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.settings.YuvOverride
import java.nio.ByteBuffer

/** Planar layouts a decoded 4:2:0 glasses frame can arrive in. */
enum class YuvFormat { NV12, NV21, I420 }

/**
 * How one raw frame buffer is laid out: pixel format plus the row stride and slice height the
 * decoder used (MediaCodec pads rows and planes to hardware alignments).
 */
data class YuvDetected(
    val format: YuvFormat,
    val rowStride: Int,
    val sliceHeight: Int,
    val byOverride: Boolean,
) {
    /** Short human label for Diagnostics, e.g. "NV12 (auto) stride 512". */
    val label: String
        get() = buildString {
            append(format.name)
            append(if (byOverride) " (override)" else " (auto)")
            append(" stride ").append(rowStride)
            append(" slice ").append(sliceHeight)
        }
}

/**
 * Pure helpers for decoded DAT frames. The SDK documents only "YUV pixel data", so the format is
 * assumed NV12 (MediaCodec's semi-planar output) unless the user overrides it in Settings; the
 * geometry (stride, slice height) is derived from the buffer size.
 */
object YuvLayout {
    private val STRIDE_ALIGNMENTS = intArrayOf(1, 16, 32, 64, 128, 256)
    private val SLICE_ALIGNMENTS = intArrayOf(1, 2, 16, 32, 64)

    /**
     * Inspects a buffer of [size] bytes holding a [width] x [height] frame. Returns null when the
     * buffer cannot hold a full 4:2:0 frame of that size (or the size is odd/empty).
     */
    fun detect(size: Int, width: Int, height: Int, override: YuvOverride): YuvDetected? {
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) return null
        val format = when (override) {
            YuvOverride.AUTO, YuvOverride.NV12 -> YuvFormat.NV12
            YuvOverride.NV21 -> YuvFormat.NV21
            YuvOverride.I420 -> YuvFormat.I420
        }
        val geometry = geometry(size, width, height, format) ?: return null
        return YuvDetected(format, geometry.first, geometry.second, override != YuvOverride.AUTO)
    }

    /** Bytes of a tightly packed 4:2:0 frame. */
    fun tightSize(width: Int, height: Int): Int = width * height * 3 / 2

    /**
     * Finds (rowStride, sliceHeight) such that [size] is exactly a padded frame, or a padded frame
     * whose trailing row padding was trimmed. Falls back to tight packing when the buffer is merely
     * larger than needed.
     */
    internal fun geometry(size: Int, width: Int, height: Int, format: YuvFormat): Pair<Int, Int>? {
        val tight = tightSize(width, height)
        if (size < tight) return null
        if (size == tight) return width to height
        // Pass 1: exact padded size (identical for semi-planar and planar 4:2:0).
        for (sa in STRIDE_ALIGNMENTS) {
            val stride = align(width, sa)
            for (ha in SLICE_ALIGNMENTS) {
                val slice = align(height, ha)
                if (stride.toLong() * slice * 3 / 2 == size.toLong()) return stride to slice
            }
        }
        // Pass 2: padded layout with the last row's padding cut off.
        for (sa in STRIDE_ALIGNMENTS) {
            val stride = align(width, sa)
            for (ha in SLICE_ALIGNMENTS) {
                val slice = align(height, ha)
                val full = stride.toLong() * slice * 3 / 2
                val min = minimalSize(stride, slice, width, height, format)
                if (size in min..full) return stride to slice
            }
        }
        return width to height
    }

    /** Smallest buffer that still contains every visible pixel of a padded layout. */
    internal fun minimalSize(stride: Int, slice: Int, width: Int, height: Int, format: YuvFormat): Long {
        val luma = stride.toLong() * slice
        return when (format) {
            YuvFormat.NV12, YuvFormat.NV21 -> luma + stride.toLong() * (height / 2 - 1) + width
            YuvFormat.I420 -> {
                val cStride = stride / 2
                val cPlane = cStride.toLong() * (slice / 2)
                luma + cPlane + cStride.toLong() * (height / 2 - 1) + width / 2
            }
        }
    }

    /**
     * Copies the visible pixels of [src] (layout [d]) into [dst] as tightly packed NV21
     * (`width*height` luma bytes followed by interleaved V,U). [src]'s position is not changed.
     */
    fun copyToNv21(src: ByteBuffer, d: YuvDetected, width: Int, height: Int, dst: ByteArray) {
        require(dst.size >= tightSize(width, height)) { "dst too small" }
        val buf = src.duplicate()
        val base = src.position()
        val stride = d.rowStride
        // Luma rows.
        for (row in 0 until height) {
            buf.position(base + row * stride)
            buf.get(dst, row * width, width)
        }
        val lumaPlane = stride * d.sliceHeight
        val chromaOut = width * height
        val chromaRows = height / 2
        when (d.format) {
            YuvFormat.NV21, YuvFormat.NV12 -> {
                for (row in 0 until chromaRows) {
                    buf.position(base + lumaPlane + row * stride)
                    buf.get(dst, chromaOut + row * width, width)
                }
                if (d.format == YuvFormat.NV12) nv12ToNv21(dst, chromaOut, width * chromaRows)
            }
            YuvFormat.I420 -> {
                val cStride = stride / 2
                val cWidth = width / 2
                val uPlane = base + lumaPlane
                val vPlane = uPlane + cStride * (d.sliceHeight / 2)
                val u = ByteArray(cWidth)
                val v = ByteArray(cWidth)
                for (row in 0 until chromaRows) {
                    buf.position(uPlane + row * cStride)
                    buf.get(u, 0, cWidth)
                    buf.position(vPlane + row * cStride)
                    buf.get(v, 0, cWidth)
                    i420RowToNv21(u, v, cWidth, dst, chromaOut + row * width)
                }
            }
        }
    }

    /** Swaps each U,V pair to V,U in place: NV12 chroma → NV21 chroma. [length] must be even. */
    fun nv12ToNv21(data: ByteArray, offset: Int, length: Int) {
        var i = offset
        val end = offset + length - 1
        while (i < end) {
            val t = data[i]
            data[i] = data[i + 1]
            data[i + 1] = t
            i += 2
        }
    }

    /**
     * Converts a tightly packed I420 frame (Y, then U plane, then V plane) into tightly packed NV21.
     */
    fun i420ToNv21(src: ByteArray, width: Int, height: Int, dst: ByteArray) {
        val luma = width * height
        System.arraycopy(src, 0, dst, 0, luma)
        val cSize = luma / 4
        var o = luma
        for (i in 0 until cSize) {
            dst[o++] = src[luma + cSize + i] // V
            dst[o++] = src[luma + i] // U
        }
    }

    private fun i420RowToNv21(u: ByteArray, v: ByteArray, cWidth: Int, dst: ByteArray, offset: Int) {
        var o = offset
        for (i in 0 until cWidth) {
            dst[o++] = v[i]
            dst[o++] = u[i]
        }
    }

    private fun align(value: Int, alignment: Int): Int =
        if (alignment <= 1) value else (value + alignment - 1) / alignment * alignment
}
