package dev.openvalet.glasses.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.FrameSourceSelector
import dev.openvalet.glasses.core.GlassesLink
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class RegistrationStatus { SDK_UNAVAILABLE, UNAVAILABLE, AVAILABLE, REGISTERING, REGISTERED, UNREGISTERING }
enum class GlassesPermission { CAMERA }
enum class GlassesPermissionState { GRANTED, DENIED, UNKNOWN }

interface GlassesRegistration {
    val state: StateFlow<RegistrationStatus>
    val isDevMode: Boolean
    fun startRegistration(activity: Activity)
    fun startUnregistration(activity: Activity)
    /** Returns true if the intent was a DAT callback and was consumed. */
    fun handleIntent(intent: Intent): Boolean
    /**
     * Continues a registration request that the Meta AI app started (received via [handleIntent]).
     * Returns false when there is nothing pending.
     */
    fun continuePendingRegistration(activity: Activity): Boolean = false
    suspend fun permission(p: GlassesPermission): GlassesPermissionState
    fun permissionContract(): ActivityResultContract<GlassesPermission, GlassesPermissionState>
}

/**
 * Entry point of the glasses package (AppGraph builds it). The constructor only creates objects;
 * `Wearables.initialize` runs on [appScope] with `dispatchers.default`.
 */
class GlassesModule(
    context: Context,
    appScope: CoroutineScope,
    settings: StateFlow<GlassesSettings>,
    dispatchers: DispatcherProvider,
    clock: Clock,
    log: Logger,
) {
    private val gateway = WearablesGateway(context, log)
    private val buffer = LatestFrameBuffer()
    private val encoder = FrameEncoder()
    private val datRegistration = DatRegistration(gateway, appScope, dispatchers, log)
    private val sessions = GlassesSessionManager(gateway, datRegistration, settings, buffer, dispatchers, clock, log)
    private val streamSource = GlassesStreamFrameSource(buffer, encoder, settings, dispatchers, clock, log)
    private val photoSource = GlassesPhotoFrameSource({ sessions.camera.value }, encoder, settings, dispatchers, clock, log)
    private val phoneSource = PhoneCameraFrameSource(context, encoder, settings, dispatchers, clock, log)

    val link: GlassesLink = sessions
    val registration: GlassesRegistration = datRegistration
    val frameSources: FrameSourceSelector = DefaultFrameSourceSelector(
        settings = { settings.value },
        stream = streamSource,
        photo = photoSource,
        phone = phoneSource,
        availability = object : FrameAvailability {
            override fun hasFreshStreamFrame(): Boolean = streamSource.hasFreshFrame()
            override fun isStreaming(): Boolean = sessions.isStreaming()
            override fun phoneCameraUsable(): Boolean = phoneSource.isUsable()
        },
    )

    private val _diagnostics = MutableStateFlow(GlassesDiagnostics.EMPTY)
    val diagnostics: StateFlow<GlassesDiagnostics> = _diagnostics.asStateFlow()

    init {
        appScope.launch(dispatchers.default) { gateway.ensureInitialized() }
        appScope.launch(dispatchers.default) {
            // Refresh diagnostics only while someone (the Diagnostics screen) observes them.
            _diagnostics.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { observed ->
                var tick = 0
                while (observed) {
                    _diagnostics.value = snapshot(
                        withPreview = tick % PREVIEW_EVERY_TICKS == 0,
                        previous = _diagnostics.value,
                        clock = clock,
                        dispatchers = dispatchers,
                        log = log,
                    )
                    tick++
                    delay(REFRESH_MS)
                }
            }
        }
    }

    private suspend fun snapshot(
        withPreview: Boolean,
        previous: GlassesDiagnostics,
        clock: Clock,
        dispatchers: DispatcherProvider,
        log: Logger,
    ): GlassesDiagnostics {
        val cam = sessions.camera.value
        val meta = buffer.latest()
        val device = gateway.firstDeviceName()
        val preview = if (withPreview && meta != null) {
            withContext(dispatchers.default) {
                runCatching {
                    buffer.acquireLatest()?.use { encoder.encodeNv21(it, PREVIEW_EDGE, PREVIEW_QUALITY).jpeg }
                }.onFailure { log.w(TAG, "preview encode failed", it) }.getOrNull()
            }
        } else {
            previous.lastPreviewJpeg.takeIf { meta != null }
        }
        return GlassesDiagnostics(
            session = buildString {
                append("registration ").append(datRegistration.state.value.name.lowercase())
                append(", ").append(sessions.phase.value.name.lowercase())
                append(", ").append(sessions.status.value)
                device?.let { append(", device ").append(it) }
                datRegistration.lastError?.let { append(", last error ").append(it) }
                if (gateway.isDevMode) append(", developer mode")
            },
            stream = cam?.let { "${it.state.value} ${it.config.quality.name.lowercase()} @${it.config.fps}fps" } ?: "off",
            yuvLayout = cam?.layout?.label ?: meta?.layout?.label ?: "unknown",
            fps = cam?.measuredFps ?: 0f,
            lastFrameAgeMs = meta?.let { clock.elapsedMs() - it.receivedElapsedMs },
            lastPreviewJpeg = preview,
        )
    }

    private companion object {
        const val TAG = "Glasses"
        const val REFRESH_MS = 1_000L
        const val PREVIEW_EVERY_TICKS = 3
        const val PREVIEW_EDGE = 320
        const val PREVIEW_QUALITY = 70
    }
}
