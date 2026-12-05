package dev.openvalet.glasses.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.openvalet.glasses.core.AudioRoute
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.SpeechOutput
import dev.openvalet.glasses.core.SpeechToText
import dev.openvalet.glasses.core.TriggerSource
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Entry point of the audio package (AppGraph builds it). The constructor creates objects only;
 * engines and the media session come up in [start] and go away in [stop].
 */
class AudioModule(
    context: Context,
    settings: StateFlow<GlassesSettings>,
    dispatchers: DispatcherProvider,
    log: Logger,
) {
    private val app = context.applicationContext
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val _diagnostics = MutableStateFlow(AudioDiagnostics.EMPTY)

    private val earcons = Earcons(app, log)
    private val btRoute = BluetoothAudioRoute(app, log) { kind, device ->
        _diagnostics.update { it.copy(route = kind, captureDevice = device) }
    }
    private val phoneStt = PhoneSpeechToText(app, dispatchers, log) { onDevice ->
        _diagnostics.update { it.copy(onDeviceRecognizer = onDevice) }
    }
    private val tts = TtsSpeaker(app, settings, dispatchers, earcons, log) { ready, engine ->
        _diagnostics.update { it.copy(ttsReady = ready, ttsEngine = engine) }
    }
    private val mediaButtons = MediaButtonTriggerSource(app, settings, log) { active ->
        _diagnostics.update { it.copy(mediaSessionActive = active) }
    }

    val route: AudioRoute = btRoute
    val stt: SpeechToText = phoneStt
    val speech: SpeechOutput = tts
    val triggers: TriggerSource = mediaButtons
    val diagnostics: StateFlow<AudioDiagnostics> = _diagnostics.asStateFlow()

    /** GlassesSessionService.onCreate: init TTS, activate the media session. Non-blocking. */
    fun start() = onMain {
        tts.start()
        mediaButtons.start()
        _diagnostics.update { it.copy(recognizerAvailable = phoneStt.isAvailable) }
    }

    /** GlassesSessionService.onDestroy: release TTS, recognizer, media session, route. */
    fun stop() = onMain {
        mediaButtons.stop()
        phoneStt.abortActive()
        tts.stop()
        earcons.release()
        btRoute.releaseAll()
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }
}
