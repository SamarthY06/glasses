package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.settings.YuvOverride
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YuvLayoutTest {

    @Test
    fun tightBufferDefaultsToNv12() {
        val d = YuvLayout.detect(504 * 896 * 3 / 2, 504, 896, YuvOverride.AUTO)!!
        assertEquals(YuvFormat.NV12, d.format)
        assertEquals(504, d.rowStride)
        assertEquals(896, d.sliceHeight)
        assertFalse(d.byOverride)
    }

    @Test
    fun overrideSelectsFormat() {
        assertEquals(YuvFormat.I420, YuvLayout.detect(24, 4, 4, YuvOverride.I420)!!.format)
        assertEquals(YuvFormat.NV21, YuvLayout.detect(24, 4, 4, YuvOverride.NV21)!!.format)
        assertEquals(YuvFormat.NV12, YuvLayout.detect(24, 4, 4, YuvOverride.NV12)!!.format)
        assertTrue(YuvLayout.detect(24, 4, 4, YuvOverride.NV12)!!.byOverride)
    }

    @Test
    fun rejectsShortOrOddBuffers() {
        assertNull(YuvLayout.detect(10, 4, 4, YuvOverride.AUTO))
        assertNull(YuvLayout.detect(100, 3, 4, YuvOverride.AUTO))
        assertNull(YuvLayout.detect(100, 0, 4, YuvOverride.AUTO))
    }

    @Test
    fun detectsPaddedStride() {
        // 504 wide padded to a 512 stride, 896 rows.
        val d = YuvLayout.detect(512 * 896 * 3 / 2, 504, 896, YuvOverride.AUTO)!!
        assertEquals(512, d.rowStride)
        assertEquals(896, d.sliceHeight)
    }

    @Test
    fun detectsPaddedStrideAndSlice() {
        val d = YuvLayout.detect(512 * 912 * 3 / 2, 504, 900, YuvOverride.AUTO)!!
        assertEquals(512, d.rowStride)
        assertEquals(912, d.sliceHeight)
    }

    @Test
    fun detectsTrimmedLastRow() {
        val stride = 512
        val size = (stride * 896 + stride * (896 / 2 - 1) + 504)
        val d = YuvLayout.detect(size, 504, 896, YuvOverride.AUTO)!!
        assertEquals(512, d.rowStride)
    }

    @Test
    fun nv12SwapsChromaPairs() {
        val uv = byteArrayOf(1, 2, 3, 4, 5, 6)
        YuvLayout.nv12ToNv21(uv, 0, 6)
        assertArrayEquals(byteArrayOf(2, 1, 4, 3, 6, 5), uv)
    }

    @Test
    fun i420ToNv21Interleaves() {
        // 4x2: Y=8 bytes, U=2, V=2.
        val src = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 20, 21)
        val dst = ByteArray(12)
        YuvLayout.i420ToNv21(src, 4, 2, dst)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11), dst)
    }

    @Test
    fun copyTightNv12() {
        val src = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 20, 11, 21) // 4x2 NV12: U,V,U,V
        val dst = ByteArray(12)
        val d = YuvLayout.detect(12, 4, 2, YuvOverride.AUTO)!!
        YuvLayout.copyToNv21(ByteBuffer.wrap(src), d, 4, 2, dst)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11), dst)
    }

    @Test
    fun copyPaddedNv12SkipsPadding() {
        // 4x2 frame, stride 16 (9 = padding byte), slice 2.
        val stride = 16
        val src = ByteArray(stride * 2 * 3 / 2) { 9 }
        byteArrayOf(0, 1, 2, 3).copyInto(src, 0)
        byteArrayOf(4, 5, 6, 7).copyInto(src, stride)
        byteArrayOf(10, 20, 11, 21).copyInto(src, stride * 2)
        val d = YuvLayout.detect(src.size, 4, 2, YuvOverride.AUTO)!!
        assertEquals(16, d.rowStride)
        val dst = ByteArray(12)
        YuvLayout.copyToNv21(ByteBuffer.wrap(src), d, 4, 2, dst)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11), dst)
    }

    @Test
    fun copyI420AndNv21AndKeepsSourcePosition() {
        val i420 = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 20, 21)
        val buf = ByteBuffer.wrap(i420)
        val dst = ByteArray(12)
        YuvLayout.copyToNv21(buf, YuvLayout.detect(12, 4, 2, YuvOverride.I420)!!, 4, 2, dst)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11), dst)
        assertEquals(0, buf.position())

        val nv21 = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11)
        val out = ByteArray(12)
        YuvLayout.copyToNv21(ByteBuffer.wrap(nv21), YuvLayout.detect(12, 4, 2, YuvOverride.NV21)!!, 4, 2, out)
        assertArrayEquals(nv21, out)
    }

    @Test
    fun copyWorksFromDirectBuffer() {
        val src = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 20, 11, 21)
        val direct = ByteBuffer.allocateDirect(src.size).put(src).also { it.flip() }
        val dst = ByteArray(12)
        YuvLayout.copyToNv21(direct, YuvLayout.detect(12, 4, 2, YuvOverride.AUTO)!!, 4, 2, dst)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 20, 10, 21, 11), dst)
    }

    @Test
    fun labelNamesFormatAndStride() {
        val label = YuvLayout.detect(512 * 896 * 3 / 2, 504, 896, YuvOverride.AUTO)!!.label
        assertTrue(label.startsWith("NV12 (auto)"))
        assertTrue(label.contains("stride 512"))
    }
}
