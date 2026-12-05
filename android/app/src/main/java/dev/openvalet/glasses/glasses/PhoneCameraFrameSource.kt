package dev.openvalet.glasses.glasses

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSource
import dev.openvalet.glasses.core.FrameSourceKind
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.GlassesSettings
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Phone back camera through CameraX `ImageCapture` (MINIMIZE_LATENCY, about 1280x720). It has its
 * own [LifecycleRegistry] that is STARTED only while a capture runs, so the camera is open only
 * for the moment a turn needs it. The sensor rotation reported by CameraX is applied.
 */
internal class PhoneCameraFrameSource(
    context: Context,
    private val encoder: FrameEncoder,
    private val settings: StateFlow<GlassesSettings>,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val log: Logger,
) : FrameSource, LifecycleOwner {
    private val app = context.applicationContext
    override val kind: FrameSourceKind = FrameSourceKind.PHONE_CAMERA

    // Created and driven on the main thread only (LifecycleRegistry enforces it).
    private var registry: LifecycleRegistry? = null
    private val captureMutex = Mutex()

    override val lifecycle: Lifecycle
        get() = registry ?: LifecycleRegistry(this).also {
            it.currentState = Lifecycle.State.CREATED
            registry = it
        }

    /** The phone has a camera and the CAMERA runtime permission is granted. Non-blocking. */
    fun isUsable(): Boolean =
        app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override suspend fun capture(): EncodedFrame? {
        if (!isUsable()) return null
        return try {
            captureMutex.withLock { withTimeoutOrNull(TIMEOUT_MS) { captureOnce() } }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log.w(TAG, "phone camera capture failed", t)
            null
        }
    }

    private suspend fun captureOnce(): EncodedFrame? {
        val requestedAt = clock.nowMs()
        val shot = withContext(dispatchers.main) {
            val provider = awaitProvider()
            val useCase = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                TARGET_SIZE,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                            ),
                        )
                        .build(),
                )
                .build()
            val owner = lifecycle as LifecycleRegistry
            try {
                provider.bindToLifecycle(this@PhoneCameraFrameSource, CameraSelector.DEFAULT_BACK_CAMERA, useCase)
                owner.currentState = Lifecycle.State.STARTED
                takePicture(useCase)
            } finally {
                withContext(NonCancellable) {
                    owner.currentState = Lifecycle.State.CREATED
                    runCatching { provider.unbind(useCase) }
                }
            }
        }
        val s = settings.value
        return withContext(dispatchers.default) {
            val bitmap = encoder.decodeSampled(shot.jpeg, s.maxEdge) ?: return@withContext null
            try {
                encoder.encodeBitmap(bitmap, shot.rotation, s.maxEdge, s.jpegQuality, requestedAt, kind)
            } finally {
                bitmap.recycle()
            }
        }
    }

    private class Shot(val jpeg: ByteArray, val rotation: Int)

    private suspend fun awaitProvider(): ProcessCameraProvider = suspendCancellableCoroutine { cont ->
        val future = ProcessCameraProvider.getInstance(app)
        future.addListener(
            {
                try {
                    cont.resume(future.get())
                } catch (t: Throwable) {
                    cont.resumeWithException(t.cause ?: t)
                }
            },
            ContextCompat.getMainExecutor(app),
        )
    }

    private suspend fun takePicture(useCase: ImageCapture): Shot = suspendCancellableCoroutine { cont ->
        useCase.takePicture(
            ContextCompat.getMainExecutor(app),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val shot = try {
                        val buf = image.planes[0].buffer
                        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                        Shot(bytes, image.imageInfo.rotationDegrees)
                    } catch (t: Throwable) {
                        image.close()
                        cont.resumeWithException(t)
                        return
                    }
                    image.close()
                    cont.resume(shot)
                }

                override fun onError(exception: ImageCaptureException) {
                    cont.resumeWithException(exception)
                }
            },
        )
    }

    private companion object {
        const val TAG = "GlassesPhoneCamera"
        const val TIMEOUT_MS = 5_000L
        val TARGET_SIZE = Size(1280, 720)
    }
}
