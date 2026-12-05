package dev.openvalet.glasses.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface StartResult {
    data object Started : StartResult
    data class MissingPermissions(val permissions: List<String>) : StartResult
}

/** Starts and stops [GlassesSessionService]; the UI observes [isRunning]. */
class SessionServiceController {
    private val running = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = running.asStateFlow()

    fun start(ctx: Context): StartResult {
        val granted = Permissions.granted(ctx)
        if (!FgsTypes.canStart(granted)) {
            return StartResult.MissingPermissions(listOf(FgsTypes.RECORD_AUDIO))
        }
        ContextCompat.startForegroundService(ctx, Intent(ctx, GlassesSessionService::class.java))
        return StartResult.Started
    }

    /**
     * Asks a running session to re-check its foreground-service types (after a permission grant or a
     * settings change). Call only while an Activity is in front: plain startService is allowed then.
     */
    fun refreshTypes(ctx: Context) {
        if (!running.value) return
        runCatching {
            ctx.startService(
                Intent(ctx, GlassesSessionService::class.java).setAction(SessionNotification.ACTION_REFRESH_TYPES),
            )
        }
    }

    fun stop(ctx: Context) {
        ctx.stopService(Intent(ctx, GlassesSessionService::class.java))
    }

    internal fun markRunning(value: Boolean) {
        running.value = value
    }
}
