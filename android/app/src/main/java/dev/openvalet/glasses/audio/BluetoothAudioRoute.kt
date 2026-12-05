package dev.openvalet.glasses.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import dev.openvalet.glasses.core.AudioRoute
import dev.openvalet.glasses.core.InputRouteKind
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.RouteHandle
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Routes the microphone to the glasses over Bluetooth SCO for speech recognition.
 * API 31+: `MODE_IN_COMMUNICATION` (needed on Samsung) + `setCommunicationDevice(BT SCO)`, waiting
 * up to [SCO_TIMEOUT_MS] for the change to be confirmed. API 29–30: `startBluetoothSco`.
 * Otherwise (no headset, timeout) the phone mic is used. Reference-counted: overlapping holders
 * share one route; the last [RouteHandle.close] restores the previous mode/device.
 */
internal class BluetoothAudioRoute(
    context: Context,
    private val log: Logger,
    private val onChange: (kind: InputRouteKind?, device: String?) -> Unit,
) : AudioRoute {
    private val app = context.applicationContext
    private val audio: AudioManager by lazy { app.getSystemService(AudioManager::class.java) }

    private class Active(val kind: InputRouteKind, val device: String?, val restore: () -> Unit)

    private val openMutex = Mutex()
    private val lock = Any()
    private var active: Active? = null
    private var refs = 0

    override suspend fun acquireInput(): RouteHandle = openMutex.withLock {
        synchronized(lock) {
            active?.let { refs++; return@withLock Handle(it.kind) }
        }
        val opened = try {
            open()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log.w(TAG, "audio route failed; using the phone mic", t)
            Active(InputRouteKind.PHONE_MIC, null) {}
        }
        synchronized(lock) {
            active = opened
            refs++
        }
        onChange(opened.kind, opened.device)
        Handle(opened.kind)
    }

    /** Releases any held route regardless of holders (service shutdown). */
    fun releaseAll() {
        val toRestore = synchronized(lock) {
            refs = 0
            active.also { active = null }
        }
        toRestore?.let(::restore)
    }

    private fun release() {
        val toRestore = synchronized(lock) {
            if (refs > 0) refs--
            if (refs == 0) active.also { active = null } else null
        }
        toRestore?.let(::restore)
    }

    private fun restore(a: Active) {
        runCatching { a.restore() }.onFailure { log.w(TAG, "restoring audio route failed", it) }
        onChange(null, null)
    }

    private inner class Handle(override val kind: InputRouteKind) : RouteHandle {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    private suspend fun open(): Active =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) openCommunicationDevice() else openLegacySco()

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun openCommunicationDevice(): Active {
        val device = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: return phoneMic()
        val previousMode = audio.mode
        val confirmed = CompletableDeferred<Unit>()
        val listener = AudioManager.OnCommunicationDeviceChangedListener { d ->
            if (d?.id == device.id) confirmed.complete(Unit)
        }
        audio.addOnCommunicationDeviceChangedListener(ContextCompat.getMainExecutor(app), listener)
        var ok = false
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            if (audio.setCommunicationDevice(device)) {
                if (audio.communicationDevice?.id == device.id) confirmed.complete(Unit)
                ok = withTimeoutOrNull(SCO_TIMEOUT_MS) { confirmed.await() } != null
            }
        } finally {
            audio.removeOnCommunicationDeviceChangedListener(listener)
            if (!ok) {
                runCatching { audio.clearCommunicationDevice() }
                audio.mode = previousMode
            }
        }
        if (!ok) {
            log.i(TAG, "glasses SCO not confirmed within ${SCO_TIMEOUT_MS}ms; phone mic")
            return phoneMic()
        }
        val name = "BT SCO: ${device.productName}"
        log.i(TAG, "input routed to $name")
        return Active(InputRouteKind.GLASSES_SCO, name) {
            audio.clearCommunicationDevice()
            audio.mode = previousMode
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WrongConstant")
    private suspend fun openLegacySco(): Active {
        val headset = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        if (headset == null || !audio.isBluetoothScoAvailableOffCall) return phoneMic()
        val previousMode = audio.mode
        val connected = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) connected.complete(Unit)
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED), ContextCompat.RECEIVER_EXPORTED,
        )
        var ok = false
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            audio.startBluetoothSco()
            audio.isBluetoothScoOn = true
            ok = withTimeoutOrNull(SCO_TIMEOUT_MS) { connected.await() } != null
        } finally {
            runCatching { app.unregisterReceiver(receiver) }
            if (!ok) {
                audio.isBluetoothScoOn = false
                audio.stopBluetoothSco()
                audio.mode = previousMode
            }
        }
        if (!ok) return phoneMic()
        val name = "BT SCO: ${headset.productName}"
        return Active(InputRouteKind.GLASSES_SCO, name) {
            audio.isBluetoothScoOn = false
            audio.stopBluetoothSco()
            audio.mode = previousMode
        }
    }

    private fun phoneMic() = Active(InputRouteKind.PHONE_MIC, "Phone microphone") {}

    private companion object {
        const val TAG = "GlassesAudioRoute"
        const val SCO_TIMEOUT_MS = 1_500L
    }
}
