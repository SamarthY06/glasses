package dev.openvalet.glasses.audio

import dev.openvalet.glasses.core.InputRouteKind

/** Snapshot for the Diagnostics screen (PLAN §11.5). */
data class AudioDiagnostics(
    val route: InputRouteKind?,
    val recognizerAvailable: Boolean,
    val onDeviceRecognizer: Boolean,
    val captureDevice: String?,         // e.g. "BT SCO: Ray-Ban Meta"
    val ttsReady: Boolean,
    val ttsEngine: String?,
    val mediaSessionActive: Boolean,
) {
    companion object {
        val EMPTY = AudioDiagnostics(
            route = null,
            recognizerAvailable = false,
            onDeviceRecognizer = false,
            captureDevice = null,
            ttsReady = false,
            ttsEngine = null,
            mediaSessionActive = false,
        )
    }
}
