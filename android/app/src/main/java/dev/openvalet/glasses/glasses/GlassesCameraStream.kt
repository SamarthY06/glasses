package dev.openvalet.glasses.glasses

import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import com.meta.wearable.dat.camera.types.CaptureError
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.DeviceSessionError
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.VideoQualitySetting
import dev.openvalet.glasses.settings.YuvOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Stream parameters taken from Settings; a change re-creates the camera. */
data class StreamConfig(val quality: VideoQualitySetting, val fps: Int)

/**
 * One glasses camera attached to a started DAT session: `addCamera` with raw (decoded YUV)
 * frames, `stream.start()`, the frame collector feeding [LatestFrameBuffer], and error handling
 * (critical → re-add after 1 s, hinge/thermal/battery/power → Paused, permission → stop).
 * [run] suspends until cancelled or the permission is denied.
 */
internal class GlassesCameraStream(
    private val session: DeviceSession,
    val config: StreamConfig,
    private val buffer: LatestFrameBuffer,
    private val yuvOverride: () -> YuvOverride,
    private val frameDispatcher: CoroutineDispatcher,
    private val clock: Clock,
    private val log: Logger,
) {
    private val _state = MutableStateFlow<CameraStreamState>(CameraStreamState.Starting)
    val state: StateFlow<CameraStreamState> = _state.asStateFlow()

    @Volatile
    private var camera: Camera? = null

    @Volatile
    var layout: YuvDetected? = null
        private set

    private val fps = FpsMeter()

    /** Measured frames per second over the last second or so. */
    val measuredFps: Float get() = fps.value(clock.elapsedMs())

    private enum class Outcome { RESTART, PERMISSION_DENIED }

    suspend fun run() {
        try {
            var attempt = 0
            while (currentCoroutineContext().isActive) {
                when (runOnce()) {
                    Outcome.PERMISSION_DENIED -> {
                        _state.value = CameraStreamState.PermissionDenied
                        return
                    }
                    Outcome.RESTART -> {
                        delay(if (attempt == 0) RESTART_DELAY_MS else GlassesStreamPolicy.retryDelayMs(attempt))
                        attempt++
                    }
                }
            }
        } finally {
            closeCamera()
            buffer.clear()
            if (_state.value != CameraStreamState.PermissionDenied) _state.value = CameraStreamState.Off
        }
    }

    /** One photo through the running stream; null if there is no stream right now. */
    suspend fun capturePhoto(): DatResult<PhotoData, CaptureError>? = camera?.stream?.capturePhoto()

    private suspend fun runOnce(): Outcome {
        _state.value = CameraStreamState.Starting
        val added = session.addCamera(
            StreamConfiguration(videoQuality = config.quality.toDat(), frameRate = config.fps, compressVideo = false),
        )
        val cam = added.getOrNull()
        if (cam == null) {
            val error = added.errorOrNull()
            log.w(TAG, "addCamera failed: ${error?.name}")
            if (error == DeviceSessionError.CAPABILITY_ALREADY_ADDED) runCatching { session.removeCamera() }
            if (error == DeviceSessionError.CAPABILITY_DENIED) return Outcome.PERMISSION_DENIED
            _state.value = CameraStreamState.Failed(error?.description ?: "Could not open the glasses camera")
            return Outcome.RESTART
        }
        camera = cam
        val stream = cam.stream
        return try {
            coroutineScope {
                val done = CompletableDeferred<Outcome>()
                // UNDISPATCHED: subscribe before start() so no transition or frame is missed.
                launch(frameDispatcher, start = CoroutineStart.UNDISPATCHED) {
                    stream.videoStream.collect { onFrame(it) }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var seenActive = false
                    stream.state.collect { s ->
                        if (GlassesStreamPolicy.isTerminalStreamState(s.name)) {
                            if (seenActive) done.complete(Outcome.RESTART)
                        } else {
                            seenActive = true
                        }
                        GlassesStreamPolicy.onStreamState(s.name, _state.value)?.let { next ->
                            if (next != CameraStreamState.Off) _state.value = next
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    stream.errorStream.collect { e ->
                        when (val action = GlassesStreamPolicy.onStreamError(e.name)) {
                            StreamErrorAction.Ignore -> log.d(TAG, "stream info: ${e.name}")
                            StreamErrorAction.Restart -> {
                                log.w(TAG, "critical stream error; re-adding the camera")
                                done.complete(Outcome.RESTART)
                            }
                            is StreamErrorAction.Pause -> _state.value = CameraStreamState.Paused(action.reason)
                            StreamErrorAction.PermissionDenied -> done.complete(Outcome.PERMISSION_DENIED)
                        }
                    }
                }
                val startError = stream.start().errorOrNull()
                if (startError != null) {
                    log.w(TAG, "stream.start failed: ${startError.name}")
                    done.complete(
                        if (GlassesStreamPolicy.onStreamError(startError.name) == StreamErrorAction.PermissionDenied) {
                            Outcome.PERMISSION_DENIED
                        } else {
                            Outcome.RESTART
                        },
                    )
                }
                val outcome = done.await()
                coroutineContext.cancelChildren()
                outcome
            }
        } finally {
            closeCamera()
        }
    }

    private fun onFrame(frame: VideoFrame) {
        if (frame.isCompressed || frame.isCodecConfig) return
        val w = frame.width
        val h = frame.height
        val data = frame.buffer
        val override = yuvOverride()
        val k = key(data.remaining(), w, h, override)
        val detected = (if (k == cachedKey) layout else null)
            ?: YuvLayout.detect(data.remaining(), w, h, override)?.also {
                layout = it
                cachedKey = k
                log.i(TAG, "frame layout ${w}x$h ${it.label}")
            }
            ?: return
        try {
            buffer.write(data, w, h, frame.presentationTimeUs, detected, clock.nowMs(), clock.elapsedMs())
            fps.tick(clock.elapsedMs())
        } catch (e: RuntimeException) {
            log.w(TAG, "dropping malformed frame", e)
        }
    }

    @Volatile
    private var cachedKey: Long = 0

    private fun key(size: Int, w: Int, h: Int, o: YuvOverride): Long =
        (size.toLong() shl 24) xor (w.toLong() shl 12) xor h.toLong() xor (o.ordinal.toLong() shl 60)

    private fun closeCamera() {
        val cam = camera ?: return
        camera = null
        runCatching { cam.close() }.onFailure { log.w(TAG, "camera.close failed", it) }
    }

    private companion object {
        const val TAG = "GlassesCamera"
        const val RESTART_DELAY_MS = 1_000L
    }
}

internal fun VideoQualitySetting.toDat(): VideoQuality = when (this) {
    VideoQualitySetting.LOW -> VideoQuality.LOW
    VideoQualitySetting.MEDIUM -> VideoQuality.MEDIUM
    VideoQualitySetting.HIGH -> VideoQuality.HIGH
}

/** Frames-per-second over a sliding one-second window. Thread-safe enough for diagnostics. */
internal class FpsMeter {
    private val stamps = LongArray(64)
    private var count = 0
    private var head = 0

    @Synchronized
    fun tick(nowMs: Long) {
        stamps[head] = nowMs
        head = (head + 1) % stamps.size
        if (count < stamps.size) count++
    }

    @Synchronized
    fun value(nowMs: Long): Float {
        var n = 0
        for (i in 0 until count) if (nowMs - stamps[i] <= 1_000) n++
        return n.toFloat()
    }
}
