package dev.openvalet.glasses.glasses

/** Snapshot for the Diagnostics screen (PLAN §11.5). Refreshed about once a second while observed. */
data class GlassesDiagnostics(
    val session: String,
    val stream: String,
    val yuvLayout: String,
    val fps: Float,
    val lastFrameAgeMs: Long?,
    /** Small JPEG of the newest frame (colour check for the YUV layout), refreshed every few seconds. */
    val lastPreviewJpeg: ByteArray?,
) {
    companion object {
        val EMPTY = GlassesDiagnostics(
            session = "not started",
            stream = "off",
            yuvLayout = "unknown",
            fps = 0f,
            lastFrameAgeMs = null,
            lastPreviewJpeg = null,
        )
    }
}
