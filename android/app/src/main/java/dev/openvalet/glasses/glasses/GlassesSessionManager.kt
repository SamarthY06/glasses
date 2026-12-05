package dev.openvalet.glasses.glasses

import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.GlassesLink
import dev.openvalet.glasses.core.GlassesStatus
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [GlassesLink] over DAT. The session loop: wait for REGISTERED and a device →
 * `createSession(AutoDeviceSelector())` → `start()`; while STARTED, keep one
 * [GlassesCameraStream] attached when the frame mode needs it and the glasses CAMERA permission
 * is granted; on STOPPED back off (1 s … 30 s) and create a new session.
 */
internal class GlassesSessionManager(
    private val gateway: WearablesGateway,
    private val registration: DatRegistration,
    private val settings: StateFlow<GlassesSettings>,
    private val buffer: LatestFrameBuffer,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val log: Logger,
) : GlassesLink {

    private val _status = MutableStateFlow<GlassesStatus>(GlassesStatus.NotRegistered)
    override val status: StateFlow<GlassesStatus> = _status.asStateFlow()

    private val _camera = MutableStateFlow<GlassesCameraStream?>(null)

    /** The attached camera, or null. Photo capture and the stream frame source read it. */
    val camera: StateFlow<GlassesCameraStream?> = _camera.asStateFlow()

    /** Glasses CAMERA permission as last checked in this session (null = not checked yet). */
    private val cameraPermission = MutableStateFlow<Boolean?>(null)

    private val _phase = MutableStateFlow(SessionPhase.WAITING)
    val phase: StateFlow<SessionPhase> = _phase.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val frameDispatcher = dispatchers.default.limitedParallelism(1)

    private val lock = Any()
    private var job: Job? = null

    /** True when the attached camera is STREAMING. */
    fun isStreaming(): Boolean = _camera.value?.state?.value == CameraStreamState.Streaming

    override fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (job?.isActive == true) return
            _status.value = GlassesStatus.Connecting
            job = scope.launch(dispatchers.default) { runLoop() }
        }
    }

    override fun stop() {
        val j = synchronized(lock) { job.also { job = null } } ?: return
        // Publish the idle status only after the loop has unwound (it may still write while cancelling).
        j.invokeOnCompletion {
            synchronized(lock) {
                if (job != null) return@invokeOnCompletion // restarted meanwhile
                _camera.value = null
                _phase.value = SessionPhase.WAITING
                buffer.clear()
                _status.value = when (registration.state.value) {
                    RegistrationStatus.SDK_UNAVAILABLE -> GlassesStatus.SdkUnavailable
                    RegistrationStatus.REGISTERED -> GlassesStatus.NoDevice
                    else -> GlassesStatus.NotRegistered
                }
            }
        }
        j.cancel()
    }

    private suspend fun runLoop() {
        if (!gateway.ensureInitialized()) {
            _status.value = GlassesStatus.SdkUnavailable
            return
        }
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            awaitRegisteredDevice()
            _phase.value = SessionPhase.CONNECTING
            _status.value = GlassesStatus.Connecting
            val started = try {
                runOneSession()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                log.e(TAG, "glasses session failed", t)
                _status.value = GlassesStatus.Error(t.message ?: "Glasses session failed")
                false
            }
            _phase.value = SessionPhase.STOPPED
            if (started) attempt = 0
            delay(GlassesStreamPolicy.retryDelayMs(attempt))
            attempt++
        }
    }

    /** Suspends until the app is registered and at least one device is known; publishes status meanwhile. */
    private suspend fun awaitRegisteredDevice() {
        combine(registration.state, gateway.deviceCount()) { reg, devices -> reg to devices }
            .first { (reg, devices) ->
                val ready = reg == RegistrationStatus.REGISTERED && devices > 0
                if (!ready) {
                    _phase.value = SessionPhase.WAITING
                    _status.value = when {
                        reg == RegistrationStatus.SDK_UNAVAILABLE -> GlassesStatus.SdkUnavailable
                        reg != RegistrationStatus.REGISTERED -> GlassesStatus.NotRegistered
                        else -> GlassesStatus.NoDevice
                    }
                }
                ready
            }
    }

    /** Runs one DAT session to its end. Returns true if it reached STARTED. */
    private suspend fun runOneSession(): Boolean {
        val created = gateway.createSession()
        val session = created.getOrNull()
        if (session == null) {
            val error = created.errorOrNull()
            log.w(TAG, "createSession failed: ${error?.name}")
            _status.value = when (error) {
                DeviceSessionError.NOT_REGISTERED -> GlassesStatus.NotRegistered
                DeviceSessionError.NO_ELIGIBLE_DEVICE -> GlassesStatus.NoDevice
                else -> GlassesStatus.Error(error?.description ?: "Could not start a glasses session")
            }
            return false
        }
        var reachedStarted = false
        try {
            coroutineScope {
                val ended = CompletableDeferred<Unit>()
                launch(start = CoroutineStart.UNDISPATCHED) {
                    session.errors.collect { e ->
                        log.w(TAG, "session error: ${e.name}")
                        if (e == DeviceSessionError.DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED ||
                            e == DeviceSessionError.INSUFFICIENT_SDK_VERSION
                        ) {
                            _status.value = GlassesStatus.Error(e.description)
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var seenActive = false
                    session.state.collect { s ->
                        when (s) {
                            DeviceSessionState.STARTING -> {
                                seenActive = true
                                _phase.value = SessionPhase.CONNECTING
                            }
                            DeviceSessionState.STARTED -> {
                                seenActive = true
                                reachedStarted = true
                                _phase.value = SessionPhase.STARTED
                            }
                            DeviceSessionState.PAUSED -> {
                                seenActive = true
                                _phase.value = SessionPhase.PAUSED
                            }
                            DeviceSessionState.STOPPING -> Unit
                            DeviceSessionState.STOPPED, DeviceSessionState.IDLE ->
                                if (seenActive) ended.complete(Unit)
                        }
                    }
                }
                launch { publishStatus() }
                launch { driveCamera(session) }
                launch {
                    delay(START_TIMEOUT_MS)
                    if (!reachedStarted) {
                        log.w(TAG, "session did not start within ${START_TIMEOUT_MS}ms")
                        ended.complete(Unit)
                    }
                }
                session.start()
                ended.await()
                coroutineContext.cancelChildren()
            }
        } finally {
            _camera.value = null
            withContext(NonCancellable) { runCatching { session.stop() } }
        }
        return reachedStarted
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun publishStatus() {
        combine(
            _phase,
            _camera.flatMapLatest { it?.state ?: flowOf(CameraStreamState.Off) },
            cameraPermission,
            settings.map { GlassesStreamPolicy.wantsGlassesCamera(it.frameMode) },
        ) { phase, cam, permission, wanted ->
            val effective = if (wanted && permission == false) CameraStreamState.PermissionDenied else cam
            GlassesStreamPolicy.linkStatus(phase, effective)
        }
            .distinctUntilChanged()
            .collect { status ->
                // A fatal session error (update required) stays visible until the session ends.
                if (_status.value !is GlassesStatus.Error || status is GlassesStatus.Error) _status.value = status
            }
    }

    /** Keeps exactly one camera attached while the session is STARTED and the camera is wanted. */
    private suspend fun driveCamera(session: DeviceSession) {
        cameraPermission.value = null
        coroutineScope {
            launch { watchPermission(cameraPermission) }
            combine(
                _phase,
                settings.map { GlassesStreamPolicy.wantsGlassesCamera(it.frameMode) }.distinctUntilChanged(),
                settings.map { StreamConfig(it.videoQuality, it.fps) }.distinctUntilChanged(),
                cameraPermission,
            ) { phase, wanted, config, ok ->
                if (phase == SessionPhase.STARTED && wanted && ok == true) config else null
            }
                .distinctUntilChanged()
                .collectLatest { config ->
                    if (config == null) {
                        _camera.value = null
                        return@collectLatest
                    }
                    val cam = GlassesCameraStream(
                        session, config, buffer, { settings.value.yuvOverride }, frameDispatcher, clock, log,
                    )
                    _camera.value = cam
                    try {
                        cam.run()
                        if (cam.state.value == CameraStreamState.PermissionDenied) cameraPermission.value = false
                    } finally {
                        if (_camera.value === cam) _camera.value = null
                    }
                }
        }
    }

    /** Checks the glasses CAMERA permission now, after each permission flow, and every 15 s while denied. */
    private suspend fun watchPermission(granted: MutableStateFlow<Boolean?>) {
        while (currentCoroutineContext().isActive) {
            if (granted.value != true) {
                val result = gateway.checkPermission(Permission.CAMERA)
                val ok = result?.getOrNull() == PermissionStatus.Granted
                if (granted.value != ok) log.i(TAG, "glasses camera permission granted=$ok")
                granted.value = ok
            }
            if (granted.value == true) {
                // Wait for a revoke (stream reports PERMISSIONS_DENIED) or a new permission flow.
                granted.first { it != true }
            } else {
                withTimeoutOrNull(PERMISSION_RECHECK_MS) { registration.permissionChanges.first() }
            }
        }
    }

    private companion object {
        const val TAG = "GlassesSession"
        const val START_TIMEOUT_MS = 20_000L
        const val PERMISSION_RECHECK_MS = 15_000L
    }
}
