package dev.openvalet.glasses.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import com.meta.wearable.dat.core.registration.RegistrationRequest
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionError
import com.meta.wearable.dat.core.types.PermissionStatus
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.Logger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * [GlassesRegistration] over DAT: registration with the Meta AI app (Developer Mode, application
 * ID `0`) and the glasses CAMERA permission. Activity-bound calls happen on the main thread (the
 * UI calls them); state is mirrored from the SDK once it is initialized.
 */
internal class DatRegistration(
    private val gateway: WearablesGateway,
    appScope: CoroutineScope,
    dispatchers: DispatcherProvider,
    private val log: Logger,
) : GlassesRegistration {

    private val _state = MutableStateFlow(RegistrationStatus.UNAVAILABLE)
    override val state: StateFlow<RegistrationStatus> = _state.asStateFlow()

    private val _permissionChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires after the user went through the glasses permission flow (re-check the stream). */
    val permissionChanges: SharedFlow<Unit> = _permissionChanges.asSharedFlow()

    /** A registration request started from the Meta AI app, continued on the next [startRegistration]. */
    private val pendingRequest = AtomicReference<RegistrationRequest?>(null)

    @Volatile
    var lastError: String? = null
        private set

    init {
        appScope.launch(dispatchers.default) {
            gateway.init.collectLatest { init ->
                when (init) {
                    SdkInit.PENDING -> _state.value = RegistrationStatus.UNAVAILABLE
                    SdkInit.FAILED -> _state.value = RegistrationStatus.SDK_UNAVAILABLE
                    SdkInit.READY -> {
                        launch {
                            gateway.registrationErrors().collect { e ->
                                lastError = e.description
                                log.w(TAG, "registration error: ${e.name}")
                            }
                        }
                        gateway.registrationState().collect { _state.value = it }
                    }
                }
            }
        }
    }

    override val isDevMode: Boolean get() = gateway.isDevMode

    override fun startRegistration(activity: Activity) {
        if (continuePendingRegistration(activity)) return
        lastError = null
        gateway.startRegistration(activity)
    }

    override fun continuePendingRegistration(activity: Activity): Boolean {
        val pending = pendingRequest.getAndSet(null) ?: return false
        val result = runCatching { pending.continueRegistration(activity) }
        if (result.isSuccess && result.getOrNull()?.isSuccess == true) return true
        log.w(TAG, "continuing the Meta AI registration request failed")
        return false
    }

    override fun startUnregistration(activity: Activity) {
        pendingRequest.getAndSet(null)?.let { runCatching { it.cancelRegistration() } }
        gateway.startUnregistration(activity)
    }

    override fun handleIntent(intent: Intent): Boolean =
        gateway.handleIntent(intent) { request ->
            log.i(TAG, "registration request from Meta AI received")
            pendingRequest.getAndSet(request)?.let { runCatching { it.cancelRegistration() } }
        }

    override suspend fun permission(p: GlassesPermission): GlassesPermissionState =
        gateway.checkPermission(p.toDat())?.toState() ?: GlassesPermissionState.UNKNOWN

    override fun permissionContract(): ActivityResultContract<GlassesPermission, GlassesPermissionState> =
        PermissionContract(gateway.newPermissionContract()) { _permissionChanges.tryEmit(Unit) }

    private class PermissionContract(
        private val inner: ActivityResultContract<Permission, DatResult<PermissionStatus, PermissionError>>,
        private val onResult: () -> Unit,
    ) : ActivityResultContract<GlassesPermission, GlassesPermissionState>() {

        override fun createIntent(context: Context, input: GlassesPermission): Intent =
            inner.createIntent(context, input.toDat())

        override fun parseResult(resultCode: Int, intent: Intent?): GlassesPermissionState =
            inner.parseResult(resultCode, intent).toState().also { onResult() }

        override fun getSynchronousResult(
            context: Context,
            input: GlassesPermission,
        ): SynchronousResult<GlassesPermissionState>? =
            inner.getSynchronousResult(context, input.toDat())?.let { SynchronousResult(it.value.toState()) }
    }

    private companion object {
        const val TAG = "GlassesRegistration"
    }
}

internal fun GlassesPermission.toDat(): Permission = when (this) {
    GlassesPermission.CAMERA -> Permission.CAMERA
}

internal fun DatResult<PermissionStatus, PermissionError>.toState(): GlassesPermissionState =
    when (getOrNull()) {
        PermissionStatus.Granted -> GlassesPermissionState.GRANTED
        PermissionStatus.Denied -> GlassesPermissionState.DENIED
        else -> GlassesPermissionState.UNKNOWN
    }
