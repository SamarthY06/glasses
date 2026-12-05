package dev.openvalet.glasses.glasses

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameScalingTest {
    @Test
    fun fitNeverUpscales() {
        assertEquals(504 to 896, FrameScaling.fit(504, 896, 1280))
        assertEquals(720 to 1280, FrameScaling.fit(720, 1280, 1280))
    }

    @Test
    fun fitScalesLongEdgeAndKeepsEven() {
        assertEquals(720 to 1280, FrameScaling.fit(1440, 2560, 1280))
        val (w, h) = FrameScaling.fit(3024, 4032, 1280)
        assertEquals(1280, h)
        assertEquals(0, w % 2)
        assertEquals(960, w)
    }

    @Test
    fun fitWithNonPositiveMaxKeepsSize() {
        assertEquals(640 to 360, FrameScaling.fit(640, 360, 0))
    }

    @Test
    fun inSampleSizeKeepsLongEdgeAboveTarget() {
        assertEquals(1, FrameScaling.inSampleSize(1280, 720, 1280))
        assertEquals(2, FrameScaling.inSampleSize(4032, 3024, 1280))
        assertEquals(1, FrameScaling.inSampleSize(2000, 1000, 1280))
    }

    @Test
    fun downscaleAveragesLumaAndSamplesChroma() {
        // 4x2 -> 2x2 is not allowed (height must shrink or stay) -> use 4x4 -> 2x2.
        val w = 4
        val h = 4
        val src = ByteArray(w * h * 3 / 2)
        for (i in 0 until w * h) src[i] = (if (i % 2 == 0) 100 else 200).toByte()
        // chroma rows (2 rows of 4 bytes): V,U pairs
        byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80).copyInto(src, w * h)
        val out = FrameScaling.downscaleNv21(src, w, h, 2, 2)
        assertEquals(6, out.size)
        for (i in 0 until 4) assertEquals(150, out[i].toInt() and 0xFF)
        assertEquals(10, out[4].toInt())
        assertEquals(20, out[5].toInt())
    }
}
