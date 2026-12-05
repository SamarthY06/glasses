package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.GlassesStatus
import dev.openvalet.glasses.settings.FrameMode

/** Glasses-side view of the glasses camera stream (independent of DAT types, so it is testable). */
sealed interface CameraStreamState {
    /** No camera attached (frame mode does not need the glasses camera, or the session is down). */
    data object Off : CameraStreamState
    data object Starting : CameraStreamState
    data object Streaming : CameraStreamState
    data class Paused(val reason: String) : CameraStreamState
    data object PermissionDenied : CameraStreamState
    data class Failed(val message: String) : CameraStreamState
}

/** Coarse lifecycle of the DAT device session, mirrored from `DeviceSessionState`. */
enum class SessionPhase { WAITING, CONNECTING, STARTED, PAUSED, STOPPED }

/** What to do with one DAT `StreamError`, decided by its enum name. */
sealed interface StreamErrorAction {
    /** Informational (`STREAM_ERROR`, `TIMEOUT`): log, keep streaming. */
    data object Ignore : StreamErrorAction
    /** `CRITICAL_STREAM_ERROR`: tear the camera down and re-add it after 1 s. */
    data object Restart : StreamErrorAction
    /** The glasses paused the stream themselves; it resumes on its own. */
    data class Pause(val reason: String) : StreamErrorAction
    /** `PERMISSIONS_DENIED`: stop and wait for the user to grant the glasses camera permission. */
    data object PermissionDenied : StreamErrorAction
}

object GlassesStreamPolicy {
    const val REASON_HINGE = "Glasses are folded or off"
    const val REASON_THERMAL = "Glasses are too hot"
    const val REASON_BATTERY = "Glasses battery is low"
    const val REASON_POWER = "Glasses hit their power limit"
    const val REASON_SESSION = "Glasses paused the session"
    const val CAMERA_PERMISSION_MESSAGE = "Glasses camera permission not granted"

    fun onStreamError(name: String): StreamErrorAction = when (name) {
        "CRITICAL_STREAM_ERROR" -> StreamErrorAction.Restart
        "HINGE_CLOSED" -> StreamErrorAction.Pause(REASON_HINGE)
        "THERMAL_HOT" -> StreamErrorAction.Pause(REASON_THERMAL)
        "BATTERY_LOW" -> StreamErrorAction.Pause(REASON_BATTERY)
        "PEAK_POWER_LIMIT" -> StreamErrorAction.Pause(REASON_POWER)
        "PERMISSIONS_DENIED" -> StreamErrorAction.PermissionDenied
        else -> StreamErrorAction.Ignore
    }

    /** Maps a DAT `StreamState` name; null means "no change worth reporting". */
    fun onStreamState(name: String, current: CameraStreamState): CameraStreamState? = when (name) {
        "STARTING", "STARTED" -> if (current is CameraStreamState.Paused) null else CameraStreamState.Starting
        "STREAMING" -> CameraStreamState.Streaming
        "PAUSED" -> if (current is CameraStreamState.Paused) null else CameraStreamState.Paused(REASON_SESSION)
        "STOPPING", "STOPPED", "CLOSED" -> CameraStreamState.Off
        else -> null
    }

    /** True for DAT stream states after which the stream will not deliver frames again. */
    fun isTerminalStreamState(name: String): Boolean = name == "STOPPED" || name == "CLOSED"

    /** Whether the frame mode needs the glasses camera attached (photo capture needs the stream too). */
    fun wantsGlassesCamera(mode: FrameMode): Boolean = when (mode) {
        FrameMode.AUTO,
        FrameMode.STREAM,
        FrameMode.PHOTO -> true
        FrameMode.PHONE,
        FrameMode.OFF -> false
    }

    /** Link status shown to core/UI once registration and a device are present. */
    fun linkStatus(phase: SessionPhase, camera: CameraStreamState): GlassesStatus = when (phase) {
        SessionPhase.WAITING, SessionPhase.CONNECTING, SessionPhase.STOPPED -> GlassesStatus.Connecting
        SessionPhase.PAUSED -> GlassesStatus.Paused(REASON_SESSION)
        SessionPhase.STARTED -> when (camera) {
            CameraStreamState.Streaming -> GlassesStatus.Ready(streaming = true)
            CameraStreamState.Off, CameraStreamState.Starting -> GlassesStatus.Ready(streaming = false)
            is CameraStreamState.Paused -> GlassesStatus.Paused(camera.reason)
            CameraStreamState.PermissionDenied -> GlassesStatus.Error(CAMERA_PERMISSION_MESSAGE)
            is CameraStreamState.Failed -> GlassesStatus.Ready(streaming = false)
        }
    }

    /** Session retry delay: 1, 2, 4, 8, 15, 30 s cap. */
    fun retryDelayMs(attempt: Int): Long {
        val steps = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000)
        return steps[attempt.coerceIn(0, steps.size - 1)]
    }
}
