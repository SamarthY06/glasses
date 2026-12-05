package dev.openvalet.glasses.glasses

import kotlin.math.max
import kotlin.math.roundToInt

/** Pure size math and NV21 downscaling used by [FrameEncoder]. */
object FrameScaling {
    /**
     * Output size for a [width] x [height] image whose long edge must be <= [maxEdge].
     * Never upscales; results are even (NV21 needs even sizes) and at least 2.
     */
    fun fit(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        require(width > 0 && height > 0) { "empty image" }
        val longEdge = max(width, height)
        if (maxEdge <= 0 || longEdge <= maxEdge) return even(width) to even(height)
        val scale = maxEdge.toDouble() / longEdge
        return even((width * scale).roundToInt()) to even((height * scale).roundToInt())
    }

    /** Largest power-of-two sample size that keeps the decoded long edge >= [maxEdge]. */
    fun inSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        if (maxEdge <= 0) return 1
        var sample = 1
        while (max(width, height) / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    /**
     * Downscales a tightly packed NV21 image with a box filter on luma and nearest chroma.
     * [dstWidth]/[dstHeight] must be even and not larger than the source.
     */
    fun downscaleNv21(src: ByteArray, width: Int, height: Int, dstWidth: Int, dstHeight: Int): ByteArray {
        require(dstWidth % 2 == 0 && dstHeight % 2 == 0) { "odd target size" }
        require(dstWidth in 2..width && dstHeight in 2..height) { "target must be a downscale" }
        val out = ByteArray(dstWidth * dstHeight * 3 / 2)
        // Luma: average the source box covered by each destination pixel.
        for (y in 0 until dstHeight) {
            val sy0 = y * height / dstHeight
            val sy1 = max(sy0 + 1, (y + 1) * height / dstHeight)
            for (x in 0 until dstWidth) {
                val sx0 = x * width / dstWidth
                val sx1 = max(sx0 + 1, (x + 1) * width / dstWidth)
                var sum = 0
                for (sy in sy0 until sy1) {
                    val row = sy * width
                    for (sx in sx0 until sx1) sum += src[row + sx].toInt() and 0xFF
                }
                out[y * dstWidth + x] = (sum / ((sy1 - sy0) * (sx1 - sx0))).toByte()
            }
        }
        // Chroma (V,U pairs at half resolution): nearest sample.
        val srcChroma = width * height
        val dstChroma = dstWidth * dstHeight
        val cw = width / 2
        val ch = height / 2
        val dcw = dstWidth / 2
        val dch = dstHeight / 2
        for (y in 0 until dch) {
            val sy = y * ch / dch
            for (x in 0 until dcw) {
                val sx = x * cw / dcw
                val s = srcChroma + sy * width + sx * 2
                val d = dstChroma + y * dstWidth + x * 2
                out[d] = src[s]
                out[d + 1] = src[s + 1]
            }
        }
        return out
    }

    private fun even(v: Int): Int = max(2, v - (v and 1))
}
