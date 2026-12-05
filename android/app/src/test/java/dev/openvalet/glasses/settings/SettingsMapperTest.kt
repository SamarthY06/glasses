package dev.openvalet.glasses.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsMapperTest {
    @Test fun `defaults round trip`() {
        assertEquals(GlassesSettings(), SettingsMapper.fromMap(SettingsMapper.toMap(GlassesSettings())))
        assertEquals(GlassesSettings(), SettingsMapper.fromMap(emptyMap()))
    }

    @Test fun `every field round trips`() {
        val s = GlassesSettings(
            endpoint = AdapterEndpoint(listOf("192.168.1.20", "10.0.0.5"), 7718, "nks-mbp"),
            language = "de-DE",
            frameMode = FrameMode.PHOTO,
            phoneCameraFallback = false,
            videoQuality = VideoQualitySetting.HIGH,
            fps = 15,
            yuvOverride = YuvOverride.I420,
            jpegQuality = 70,
            maxEdge = 960,
            mediaButtons = false,
            speakNarration = false,
            speechRate = 1.3f,
        )
        assertEquals(s, SettingsMapper.fromMap(SettingsMapper.toMap(s)))
    }

    @Test fun `endpoint without a name round trips`() {
        val s = GlassesSettings(endpoint = AdapterEndpoint(listOf("h"), 1, null))
        assertEquals(s, SettingsMapper.fromMap(SettingsMapper.toMap(s)))
    }

    @Test fun `invalid stored values fall back to defaults`() {
        val d = GlassesSettings()
        val s = SettingsMapper.fromMap(
            mapOf(
                SettingsMapper.HOSTS to "a",
                SettingsMapper.PORT to 99_999,
                SettingsMapper.LANGUAGE to "not a tag!",
                SettingsMapper.FRAME_MODE to "HOLOGRAM",
                SettingsMapper.FPS to 13,
                SettingsMapper.JPEG_QUALITY to 5,
                SettingsMapper.MAX_EDGE to 10,
                SettingsMapper.SPEECH_RATE to 9f,
                SettingsMapper.MEDIA_BUTTONS to "yes",
            ),
        )
        assertNull(s.endpoint)
        assertEquals(d.copy(endpoint = null), s)
    }
}
