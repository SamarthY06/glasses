package dev.openvalet.glasses.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.registration.RegistrationRequest
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionError
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationError
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.WearablesError
import dev.openvalet.glasses.core.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Outcome of `Wearables.initialize`. */
enum class SdkInit { PENDING, READY, FAILED }

/**
 * Thin wrapper over the DAT `Wearables` singleton: the only class besides the camera classes that
 * touches it. Every call is guarded, because the SDK throws when it is not initialized and
 * initialization can fail (no Meta AI app, missing Bluetooth permission).
 */
internal class WearablesGateway(context: Context, private val log: Logger) {
    private val app = context.applicationContext
    private val gate = SdkInitGate(
        initialize = {
            val result = Wearables.initialize(app)
            result.isSuccess || result.errorOrNull() == WearablesError.ALREADY_INITIALIZED
        },
        log = log,
    )
    val init: StateFlow<SdkInit> = gate.state

    /** Runs `Wearables.initialize` once; a failed attempt is retried on the next call. Call off main. */
    suspend fun ensureInitialized(): Boolean = gate.ensure()

    val isReady: Boolean get() = gate.isReady

    val isDevMode: Boolean
        get() = isReady && guard("isDevMode", false) { Wearables.isDevMode }

    fun registrationState(): Flow<RegistrationStatus> =
        if (!isReady) flowOf(RegistrationStatus.SDK_UNAVAILABLE)
        else guard("registrationState", flowOf(RegistrationStatus.SDK_UNAVAILABLE)) {
            Wearables.registrationState.map { it.toStatus() }
        }

    fun registrationErrors(): Flow<RegistrationError> =
        if (!isReady) emptyFlow() else guard("registrationErrors", emptyFlow()) { Wearables.registrationErrorStream }

    /** Number of glasses the SDK currently knows about. */
    fun deviceCount(): Flow<Int> =
        if (!isReady) flowOf(0) else guard("devices", flowOf(0)) { Wearables.devices.map { it.size } }

    /** Name of the first known device, for Diagnostics. */
    fun firstDeviceName(): String? = if (!isReady) null else guard("devicesMetadata", null) {
        val id = Wearables.devices.value.firstOrNull() ?: return@guard null
        Wearables.devicesMetadata[id]?.value?.name
    }

    fun createSession(): DatResult<DeviceSession, DeviceSessionError> =
        Wearables.createSession(AutoDeviceSelector())

    fun startRegistration(activity: Activity) {
        guard("startRegistration", Unit) { Wearables.startRegistration(activity) }
    }

    fun startUnregistration(activity: Activity) {
        guard("startUnregistration", Unit) { Wearables.startUnregistration(activity) }
    }

    /**
     * True if [intent] was a DAT callback; [onRequest] receives Meta AI–initiated registration requests.
     * Initializes the SDK synchronously first: a callback that cold-starts the app arrives before the
     * background init in [GlassesModule] has run, and `Wearables.handleIntent` throws when uninitialized.
     */
    fun handleIntent(intent: Intent, onRequest: (RegistrationRequest) -> Unit): Boolean {
        // only a possible DAT callback is worth initializing on the main thread for (not launcher starts)
        if (!isReady && !isDatCallbackCandidate(intent.action, intent.data?.scheme)) return false
        return gate.whenReady(false) {
            guard("handleIntent", false) { Wearables.handleIntent(intent, onRequest).getOrDefault(false) == true }
        }
    }

    suspend fun checkPermission(permission: Permission): DatResult<PermissionStatus, PermissionError>? {
        if (!isReady) return null
        return try {
            Wearables.checkPermissionStatus(permission)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log.w(TAG, "checkPermissionStatus threw", t)
            null
        }
    }

    fun newPermissionContract(): ActivityResultContract<Permission, DatResult<PermissionStatus, PermissionError>> =
        Wearables.RequestPermissionContract()

    private inline fun <T> guard(what: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        log.w(TAG, "DAT $what failed", t)
        fallback
    }

    companion object {
        private const val TAG = "GlassesWearables"

        /** DAT callbacks reach the app as `glasses://` VIEW intents (see the manifest). */
        fun isDatCallbackCandidate(action: String?, scheme: String?): Boolean =
            action == Intent.ACTION_VIEW && scheme.equals("glasses", ignoreCase = true)
    }
}

internal fun RegistrationState.toStatus(): RegistrationStatus = when (this) {
    RegistrationState.UNAVAILABLE -> RegistrationStatus.UNAVAILABLE
    RegistrationState.AVAILABLE -> RegistrationStatus.AVAILABLE
    RegistrationState.REGISTERING -> RegistrationStatus.REGISTERING
    RegistrationState.REGISTERED -> RegistrationStatus.REGISTERED
    RegistrationState.UNREGISTERING -> RegistrationStatus.UNREGISTERING
}
