package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs the DAT SDK's synchronous `initialize` at most once successfully; a failed attempt is retried on
 * the next call. Callable from any thread, including main: a Meta AI callback intent that cold-starts the
 * app arrives before the background init has run, and must initialize on the spot instead of being dropped.
 */
internal class SdkInitGate(private val initialize: () -> Boolean, private val log: Logger) {
    private val lock = Any()
    private val _state = MutableStateFlow(SdkInit.PENDING)
    val state: StateFlow<SdkInit> = _state.asStateFlow()

    val isReady: Boolean get() = _state.value == SdkInit.READY

    /** Initializes now if needed; true when the SDK is ready. */
    fun ensure(): Boolean {
        if (isReady) return true
        return synchronized(lock) {
            if (isReady) return@synchronized true
            val ok = try {
                initialize()
            } catch (t: Throwable) {
                log.w(TAG, "Wearables.initialize threw", t)
                false
            }
            _state.value = if (ok) SdkInit.READY else SdkInit.FAILED
            if (!ok) log.w(TAG, "DAT SDK unavailable")
            ok
        }
    }

    /** Runs [block] once the SDK is ready, initializing synchronously first; [fallback] if it cannot be. */
    inline fun <T> whenReady(fallback: T, block: () -> T): T = if (ensure()) block() else fallback

    private companion object {
        const val TAG = "GlassesWearables"
    }
}
