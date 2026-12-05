package dev.openvalet.glasses

import android.app.Application
import android.os.SystemClock
import android.util.Log
import dev.openvalet.glasses.audio.AudioModule
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DefaultDispatchers
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.SessionDeps
import dev.openvalet.glasses.core.SessionOrchestrator
import dev.openvalet.glasses.glasses.GlassesModule
import dev.openvalet.glasses.net.AdapterClient
import dev.openvalet.glasses.net.HttpClients
import dev.openvalet.glasses.net.NetworkMonitor
import dev.openvalet.glasses.service.NotificationTriggerSource
import dev.openvalet.glasses.service.SessionServiceController
import dev.openvalet.glasses.settings.SettingsRepository
import dev.openvalet.glasses.settings.TokenStore
import dev.openvalet.glasses.ui.ScreenTriggerSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Manual DI: the only place where concrete classes meet. Constructors do no I/O. */
class AppGraph(app: Application) {
    val log: Logger = AndroidLogger
    val clock: Clock = AndroidClock

    val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, t -> log.e("App", "uncaught coroutine failure", t) },
    )

    val settings = SettingsRepository(app, applicationScope)
    val tokens = TokenStore(app)
    val http = HttpClients { tokens.current() }
    val network = NetworkMonitor(app)
    val glasses = GlassesModule(app, applicationScope, settings.settings, DefaultDispatchers, clock, log)
    val audio = AudioModule(app, settings.settings, DefaultDispatchers, log)
    val adapter = AdapterClient(http, settings, tokens, network, DefaultDispatchers, clock, log)
    val screenTriggers = ScreenTriggerSource()
    val notificationTriggers = NotificationTriggerSource()
    val orchestrator = SessionOrchestrator(
        SessionDeps(
            frames = glasses.frameSources,
            stt = audio.stt,
            route = audio.route,
            speech = audio.speech,
            adapter = adapter,
            glasses = glasses.link,
            triggers = listOf(screenTriggers, notificationTriggers, audio.triggers),
        ),
        settings.settings,
        DefaultDispatchers,
        clock,
        log,
    )
    val serviceController = SessionServiceController()
}

/** Logcat logger. Callers never pass tokens; long messages are cut. */
private object AndroidLogger : Logger {
    private const val PREFIX = "Glasses/"
    private fun tag(t: String) = (PREFIX + t).take(23)
    private fun clip(m: String) = if (m.length > 2_000) m.take(2_000) + "…" else m

    override fun d(tag: String, msg: String) {
        if (BuildConfig.DEBUG) Log.d(tag(tag), clip(msg))
    }

    override fun i(tag: String, msg: String) {
        Log.i(tag(tag), clip(msg))
    }

    override fun w(tag: String, msg: String, t: Throwable?) {
        Log.w(tag(tag), clip(msg), t)
    }

    override fun e(tag: String, msg: String, t: Throwable?) {
        Log.e(tag(tag), clip(msg), t)
    }
}

private object AndroidClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}
