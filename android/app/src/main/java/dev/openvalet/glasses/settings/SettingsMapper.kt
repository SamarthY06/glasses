package dev.openvalet.glasses.settings

/**
 * Pure mapping between [GlassesSettings] and a flat key/value map (the shape of DataStore Preferences).
 * Unknown or invalid stored values fall back to the defaults, so a bad value never crashes the app.
 */
object SettingsMapper {
    const val HOSTS = "endpoint_hosts"
    const val PORT = "endpoint_port"
    const val NAME = "endpoint_name"
    const val LANGUAGE = "language"
    const val FRAME_MODE = "frame_mode"
    const val PHONE_CAMERA_FALLBACK = "phone_camera_fallback"
    const val VIDEO_QUALITY = "video_quality"
    const val FPS = "fps"
    const val YUV_OVERRIDE = "yuv_override"
    const val JPEG_QUALITY = "jpeg_quality"
    const val MAX_EDGE = "max_edge"
    const val MEDIA_BUTTONS = "media_buttons"
    const val SPEAK_NARRATION = "speak_narration"
    const val SPEECH_RATE = "speech_rate"

    val ALLOWED_FPS = listOf(2, 7, 15, 24, 30)
    private val LANG = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

    fun toMap(s: GlassesSettings): Map<String, Any> = buildMap {
        s.endpoint?.let { ep ->
            put(HOSTS, ep.hosts.joinToString(","))
            put(PORT, ep.port)
            ep.name?.let { put(NAME, it) }
        }
        put(LANGUAGE, s.language)
        put(FRAME_MODE, s.frameMode.name)
        put(PHONE_CAMERA_FALLBACK, s.phoneCameraFallback)
        put(VIDEO_QUALITY, s.videoQuality.name)
        put(FPS, s.fps)
        put(YUV_OVERRIDE, s.yuvOverride.name)
        put(JPEG_QUALITY, s.jpegQuality)
        put(MAX_EDGE, s.maxEdge)
        put(MEDIA_BUTTONS, s.mediaButtons)
        put(SPEAK_NARRATION, s.speakNarration)
        put(SPEECH_RATE, s.speechRate)
    }

    fun fromMap(m: Map<String, Any?>): GlassesSettings {
        val d = GlassesSettings()
        return GlassesSettings(
            endpoint = endpointOf(m),
            language = (m[LANGUAGE] as? String)?.takeIf { LANG.matches(it) } ?: d.language,
            frameMode = enumOr(m[FRAME_MODE], d.frameMode),
            phoneCameraFallback = m[PHONE_CAMERA_FALLBACK] as? Boolean ?: d.phoneCameraFallback,
            videoQuality = enumOr(m[VIDEO_QUALITY], d.videoQuality),
            fps = (m[FPS] as? Int)?.takeIf { it in ALLOWED_FPS } ?: d.fps,
            yuvOverride = enumOr(m[YUV_OVERRIDE], d.yuvOverride),
            jpegQuality = (m[JPEG_QUALITY] as? Int)?.takeIf { it in 30..100 } ?: d.jpegQuality,
            maxEdge = (m[MAX_EDGE] as? Int)?.takeIf { it in 320..4096 } ?: d.maxEdge,
            mediaButtons = m[MEDIA_BUTTONS] as? Boolean ?: d.mediaButtons,
            speakNarration = m[SPEAK_NARRATION] as? Boolean ?: d.speakNarration,
            speechRate = (m[SPEECH_RATE] as? Float)?.takeIf { it in 0.5f..2.0f } ?: d.speechRate,
        )
    }

    private fun endpointOf(m: Map<String, Any?>): AdapterEndpoint? {
        val hosts = (m[HOSTS] as? String)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        val port = m[PORT] as? Int
        if (hosts.isNullOrEmpty() || port == null || port !in 1..65535) return null
        return AdapterEndpoint(hosts, port, (m[NAME] as? String)?.takeIf { it.isNotBlank() })
    }

    private inline fun <reified E : Enum<E>> enumOr(raw: Any?, default: E): E =
        (raw as? String)?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default
}
