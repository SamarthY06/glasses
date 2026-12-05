package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSource
import dev.openvalet.glasses.core.FrameSourceKind
import dev.openvalet.glasses.settings.FrameMode
import dev.openvalet.glasses.settings.GlassesSettings
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DefaultFrameSourceSelectorTest {
    private class Src(override val kind: FrameSourceKind) : FrameSource {
        override suspend fun capture(): EncodedFrame? = null
    }

    private class Avail(var fresh: Boolean = false, var streaming: Boolean = false, var phone: Boolean = false) :
        FrameAvailability {
        override fun hasFreshStreamFrame() = fresh
        override fun isStreaming() = streaming
        override fun phoneCameraUsable() = phone
    }

    private val stream = Src(FrameSourceKind.GLASSES_STREAM)
    private val photo = Src(FrameSourceKind.GLASSES_PHOTO)
    private val phone = Src(FrameSourceKind.PHONE_CAMERA)
    private var settings = GlassesSettings()
    private val avail = Avail()
    private val selector = DefaultFrameSourceSelector({ settings }, stream, photo, phone, avail)

    @Test
    fun autoPrefersFreshStreamFrame() {
        avail.fresh = true; avail.streaming = true; avail.phone = true
        assertSame(stream, selector.select())
    }

    @Test
    fun autoUsesPhotoOnlyWhileStreaming() {
        avail.streaming = true; avail.phone = true
        assertSame(photo, selector.select())
    }

    @Test
    fun autoFallsBackToPhoneCamera() {
        avail.phone = true
        assertSame(phone, selector.select())
    }

    @Test
    fun autoWithoutFallbackIsTextOnly() {
        settings = settings.copy(phoneCameraFallback = false)
        avail.phone = true
        assertNull(selector.select())
    }

    @Test
    fun autoWithNothingIsTextOnly() {
        assertNull(selector.select())
    }

    @Test
    fun offIsAlwaysTextOnly() {
        settings = settings.copy(frameMode = FrameMode.OFF)
        avail.fresh = true; avail.streaming = true; avail.phone = true
        assertNull(selector.select())
    }

    @Test
    fun phoneModeNeedsUsableCamera() {
        settings = settings.copy(frameMode = FrameMode.PHONE)
        avail.fresh = true
        assertNull(selector.select())
        avail.phone = true
        assertSame(phone, selector.select())
    }

    @Test
    fun streamModeNeverFallsBack() {
        settings = settings.copy(frameMode = FrameMode.STREAM)
        avail.phone = true
        assertNull(selector.select())
        avail.streaming = true
        assertSame(stream, selector.select())
        avail.streaming = false; avail.fresh = true
        assertSame(stream, selector.select())
    }

    @Test
    fun photoModeNeedsStreaming() {
        settings = settings.copy(frameMode = FrameMode.PHOTO)
        avail.fresh = true; avail.phone = true
        assertNull(selector.select())
        avail.streaming = true
        assertSame(photo, selector.select())
    }

    @Test
    fun settingsAreReadPerCall() {
        avail.phone = true
        assertSame(phone, selector.select())
        settings = settings.copy(frameMode = FrameMode.OFF)
        assertNull(selector.select())
    }
}
