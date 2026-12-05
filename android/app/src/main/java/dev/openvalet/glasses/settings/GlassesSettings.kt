package dev.openvalet.glasses.settings

enum class FrameMode { AUTO, STREAM, PHOTO, PHONE, OFF }
enum class YuvOverride { AUTO, NV12, NV21, I420 }
enum class VideoQualitySetting { LOW, MEDIUM, HIGH }

data class AdapterEndpoint(val hosts: List<String>, val port: Int, val name: String?)

data class GlassesSettings(
    val endpoint: AdapterEndpoint? = null,
    val language: String = "en-US",
    val frameMode: FrameMode = FrameMode.AUTO,
    val phoneCameraFallback: Boolean = true,
    val videoQuality: VideoQualitySetting = VideoQualitySetting.MEDIUM,
    val fps: Int = 7,                       // one of 2, 7, 15, 24, 30
    val yuvOverride: YuvOverride = YuvOverride.AUTO,
    val jpegQuality: Int = 80,
    val maxEdge: Int = 1280,
    val mediaButtons: Boolean = true,
    val speakNarration: Boolean = true,
    val speechRate: Float = 1.0f,           // TextToSpeech.setSpeechRate
)
