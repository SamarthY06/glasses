package dev.openvalet.glasses.audio

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.SpeechToText
import dev.openvalet.glasses.core.SttErrorKind
import dev.openvalet.glasses.core.SttException
import dev.openvalet.glasses.core.SttResult
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn

/**
 * [SpeechToText] over the phone's `SpeechRecognizer`. Uses the on-device recognizer when the
 * device has one (API 31+), else the default (network) recognizer. Every recognizer call runs on
 * the main thread (the flow is `flowOn(main)`); results arrive through a `callbackFlow`.
 * Busy/client errors recreate the recognizer and retry once; on-device "unavailable" errors switch
 * to the network recognizer for the rest of the process and retry once. [listen]'s `maxMs` and
 * [finish] both call `stopListening()`; if no result follows within [FINALIZE_GRACE_MS], the last
 * partial becomes the Final.
 */
internal class PhoneSpeechToText(
    context: Context,
    private val dispatchers: DispatcherProvider,
    private val log: Logger,
    private val onRecognizerChange: (onDevice: Boolean) -> Unit,
) : SpeechToText {
    private val app = context.applicationContext
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Cleared for the whole process once the on-device recognizer reports it cannot serve us. */
    @Volatile
    private var onDeviceAllowed = true
    private val active = AtomicReference<Session?>(null)

    override val isAvailable: Boolean
        get() = hasPermission() && (SpeechRecognizer.isRecognitionAvailable(app) || onDeviceAvailable())

    override fun listen(languageTag: String, maxMs: Long): Flow<SttResult> = callbackFlow {
        val session = Session(this, languageTag, maxMs)
        active.getAndSet(session)?.abort()
        session.begin()
        awaitClose {
            session.abort()
            active.compareAndSet(session, null)
        }
    }.flowOn(dispatchers.main)

    override fun finish() {
        val session = active.get() ?: return
        main.post { session.finishNow() }
    }

    /** Aborts any running recognition (service shutdown). */
    fun abortActive() {
        val session = active.getAndSet(null) ?: return
        main.post { session.abort() }
    }

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun onDeviceAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(app)

    /** One listen() call. Confined to the main thread. */
    private inner class Session(
        private val out: ProducerScope<SttResult>,
        private val languageTag: String,
        private val maxMs: Long,
    ) : RecognitionListener {
        private var recognizer: SpeechRecognizer? = null
        private var onDevice = false
        private var retried = false
        private var stopping = false
        private var done = false
        private var lastPartial = ""
        private val stopTimer = Runnable { finishNow() }
        private val finalizeTimer = Runnable { emitFinal(lastPartial, null) }

        fun begin() {
            if (!hasPermission()) {
                fail(SttErrorKind.NO_PERMISSION, "RECORD_AUDIO not granted")
                return
            }
            if (!SpeechRecognizer.isRecognitionAvailable(app) && !onDeviceAvailable()) {
                fail(SttErrorKind.UNAVAILABLE, "no speech recognizer on this device")
                return
            }
            main.postDelayed(stopTimer, maxMs.coerceAtLeast(1))
            startRecognizer()
        }

        private fun startRecognizer() {
            destroyRecognizer()
            onDevice = onDeviceAllowed && onDeviceAvailable()
            val r = try {
                if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(app)
                }
            } catch (t: Throwable) {
                log.w(TAG, "creating the recognizer failed", t)
                fail(SttErrorKind.UNAVAILABLE, t.message)
                return
            }
            recognizer = r
            onRecognizerChange(onDevice)
            r.setRecognitionListener(this)
            r.startListening(intent())
        }

        private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
        }

        fun finishNow() {
            if (done || stopping) return
            stopping = true
            main.removeCallbacks(stopTimer)
            runCatching { recognizer?.stopListening() }
            main.postDelayed(finalizeTimer, FINALIZE_GRACE_MS)
        }

        fun abort() {
            if (done) return
            done = true
            clearTimers()
            runCatching { recognizer?.cancel() }
            destroyRecognizer()
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (done) return
            val text = firstResult(partialResults)?.trim().orEmpty()
            if (text.isNotEmpty() && text != lastPartial) {
                lastPartial = text
                out.trySend(SttResult.Partial(text))
            }
        }

        override fun onResults(results: Bundle?) {
            if (done) return
            val text = firstResult(results)?.trim().takeUnless { it.isNullOrEmpty() } ?: lastPartial
            val confidence = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                ?.firstOrNull()
                ?.takeIf { it > 0f }
            emitFinal(text, confidence)
        }

        override fun onError(error: Int) {
            if (done) return
            log.d(TAG, "recognizer error $error (onDevice=$onDevice)")
            when (val action = SttErrorMapper.map(error, onDevice)) {
                SttErrorAction.EmptyFinal -> emitFinal(lastPartial, null)
                is SttErrorAction.Recreate -> retryOr(action.kindIfExhausted)
                is SttErrorAction.SwitchToNetwork -> {
                    onDeviceAllowed = false
                    log.i(TAG, "on-device recognizer unavailable; using the network recognizer")
                    retryOr(action.kindIfExhausted)
                }
                is SttErrorAction.Fail ->
                    if (lastPartial.isNotEmpty() && stopping) emitFinal(lastPartial, null) else fail(action.kind, "error $error")
            }
        }

        private fun retryOr(kind: SttErrorKind) {
            when {
                stopping -> emitFinal(lastPartial, null)
                !retried -> {
                    retried = true
                    startRecognizer()
                }
                else -> fail(kind, "recognizer failed after retry")
            }
        }

        private fun emitFinal(text: String, confidence: Float?) {
            if (done) return
            done = true
            clearTimers()
            out.trySend(SttResult.Final(text, confidence))
            destroyRecognizer()
            out.close()
        }

        private fun fail(kind: SttErrorKind, message: String?) {
            if (done) return
            done = true
            clearTimers()
            destroyRecognizer()
            out.close(SttException(kind, message))
        }

        private fun clearTimers() {
            main.removeCallbacks(stopTimer)
            main.removeCallbacks(finalizeTimer)
        }

        private fun destroyRecognizer() {
            val r = recognizer ?: return
            recognizer = null
            runCatching { r.destroy() }
        }

        private fun firstResult(b: Bundle?): String? =
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private companion object {
        const val TAG = "GlassesStt"
        const val FINALIZE_GRACE_MS = 1_500L
    }
}
