package dev.openvalet.glasses.service

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.openvalet.glasses.AppGraph
import dev.openvalet.glasses.GlassesApp
import dev.openvalet.glasses.core.LinkStatus
import dev.openvalet.glasses.core.Phase
import dev.openvalet.glasses.core.SessionState
import dev.openvalet.glasses.core.TriggerKind
import dev.openvalet.glasses.core.turnId
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the session: audio, glasses link, adapter link and the orchestrator all run
 * in [lifecycleScope] and stop with the service.
 */
class GlassesSessionService : LifecycleService() {
    private lateinit var graph: AppGraph
    private var started = false
    private var fgsTypes = 0
    private var lastView: NotificationView? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        graph = (application as GlassesApp).graph
        val granted = Permissions.granted(this)
        if (!FgsTypes.canStart(granted)) {
            failStart("missing RECORD_AUDIO")
            return
        }
        val types = wantedTypes(granted)
        try {
            ServiceCompat.startForeground(
                this,
                SessionNotification.NOTIFICATION_ID,
                SessionNotification.build(this, "Starting", busy = false),
                types,
            )
        } catch (e: Exception) {
            graph.log.e(TAG, "startForeground failed", e)
            failStart(e.javaClass.simpleName)
            return
        }
        fgsTypes = types
        started = true
        acquireWifiLock()
        graph.audio.start()
        graph.glasses.link.start(lifecycleScope)
        graph.adapter.start(lifecycleScope)
        graph.orchestrator.start(lifecycleScope)
        graph.serviceController.markRunning(true)

        lifecycleScope.launch {
            graph.orchestrator.state
                .map { NotificationView.of(it) }
                .distinctUntilChanged()
                .collect { view ->
                    lastView = view
                    updateNotification(view)
                    holdWakeLock(view.busy)
                }
        }
        lifecycleScope.launch {
            // Turning the phone camera on mid-session needs the camera type, or background captures fail.
            graph.settings.settings
                .map { FgsTypes.usesPhoneCamera(it.phoneCameraFallback, it.frameMode) }
                .distinctUntilChanged()
                .collect { refreshFgsTypes() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!started) return START_NOT_STICKY
        when (intent?.action) {
            SessionNotification.ACTION_TALK -> graph.notificationTriggers.emit(TriggerKind.TOGGLE)
            SessionNotification.ACTION_STOP_TALKING -> graph.notificationTriggers.emit(TriggerKind.INTERRUPT)
            SessionNotification.ACTION_STOP -> stopSelf()
            else -> refreshFgsTypes() // e.g. ACTION_REFRESH_TYPES after a permission grant
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (started) {
            graph.orchestrator.stop()
            graph.adapter.stop()
            graph.glasses.link.stop()
            graph.audio.stop()
            graph.serviceController.markRunning(false)
        }
        releaseWakeLock()
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        super.onDestroy()
    }

    private fun wantedTypes(granted: Set<String>): Int {
        val settings = graph.settings.settings.value
        return FgsTypes.fgsTypesFor(granted, FgsTypes.usesPhoneCamera(settings.phoneCameraFallback, settings.frameMode))
    }

    /** Re-promotes with the types the current settings and permissions need. Runs while the UI is in front. */
    private fun refreshFgsTypes() {
        if (!started) return
        val types = wantedTypes(Permissions.granted(this))
        if (types == fgsTypes) return
        try {
            val view = lastView
            ServiceCompat.startForeground(
                this,
                SessionNotification.NOTIFICATION_ID,
                SessionNotification.build(this, view?.text ?: "Ready", view?.busy ?: false),
                types,
            )
            graph.log.i(TAG, "foreground types $fgsTypes -> $types")
            fgsTypes = types
        } catch (e: Exception) {
            graph.log.w(TAG, "could not update foreground types", e)
        }
    }

    /**
     * The service was started with startForegroundService, so it must call startForeground before
     * stopping, or the system crashes the app. Promote with the always-allowed type and the failure
     * notification, detach it so it stays visible, then stop.
     */
    private fun failStart(reason: String) {
        graph.log.w(TAG, "session not started: $reason")
        val promoted = try {
            ServiceCompat.startForeground(
                this,
                SessionNotification.FAILURE_NOTIFICATION_ID,
                SessionNotification.buildStartFailed(this),
                FgsTypes.FAILED_START_TYPE,
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            true
        } catch (e: Exception) {
            graph.log.w(TAG, "could not satisfy the foreground contract", e)
            false
        }
        if (!promoted) {
            getSystemService(NotificationManager::class.java)
                ?.notify(SessionNotification.FAILURE_NOTIFICATION_ID, SessionNotification.buildStartFailed(this))
        }
        stopSelf()
    }

    private fun updateNotification(view: NotificationView) {
        getSystemService(NotificationManager::class.java)
            ?.notify(SessionNotification.NOTIFICATION_ID, SessionNotification.build(this, view.text, view.busy))
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "glasses:session").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    /** Partial wake lock only while a turn is open, capped at 3 minutes per acquisition. */
    @SuppressLint("WakelockTimeout")
    private fun holdWakeLock(busy: Boolean) {
        if (!busy) {
            releaseWakeLock()
            return
        }
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glasses:turn")
            ?.apply { setReferenceCounted(false) }
            ?.also { wakeLock = it }
        lock?.acquire(WAKE_LOCK_CAP_MS)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    /** What the notification shows; equal views do not re-post. */
    private data class NotificationView(val text: String, val busy: Boolean) {
        companion object {
            fun of(s: SessionState): NotificationView {
                val busy = s.phase.turnId != null
                val text = when (val p = s.phase) {
                    is Phase.Listening -> "Listening"
                    is Phase.Answering -> s.statusLine ?: if (p.replied) "Answering" else "Thinking"
                    is Phase.Confirming -> "Waiting for your yes or no"
                    else -> when (val l = s.link) {
                        is LinkStatus.Connected -> "Ready"
                        LinkStatus.Connecting -> "Connecting to your Mac"
                        LinkStatus.Unpaired -> "Not paired with a Mac"
                        is LinkStatus.Disconnected -> "Mac unreachable (${l.reason.name.lowercase()})"
                    }
                }
                return NotificationView(text, busy)
            }
        }
    }

    private companion object {
        const val TAG = "GlassesSessionService"
        const val WAKE_LOCK_CAP_MS = 3 * 60 * 1000L
    }
}
