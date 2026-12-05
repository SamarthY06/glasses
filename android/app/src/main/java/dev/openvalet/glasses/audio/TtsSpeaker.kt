package dev.openvalet.glasses.audio

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.Earcon
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.SpeechOutput
import dev.openvalet.glasses.settings.GlassesSettings
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [SpeechOutput] over Android `TextToSpeech`. Audio attributes USAGE_ASSISTANT /
 * CONTENT_TYPE_SPEECH so the system plays it on the glasses when they are the active output.
 * [speak] suspends until the engine reports done; cancelling it stops the engine at once.
 * TextToSpeech calls run on the main thread (each is sub-millisecond).
 */
internal class TtsSpeaker(
    context: Context,
    private val settings: StateFlow<GlassesSettings>,
    private val dispatchers: DispatcherProvider,
    private val earcons: Earcons,
    private val log: Logger,
    private val onReady: (ready: Boolean, engine: String?) -> Unit,
) : SpeechOutput {
    private val app = context.applicationContext

    // Main-thread confined.
    private var tts: TextToSpeech? = null
    private var appliedLanguage: String? = null

    @Volatile
    private var ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val ids = AtomicLong()

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) {
            utteranceId?.let { pending[it]?.complete(true) }
        }

        @Suppress("OVERRIDE_DEPRECATION") // still called by engines that do not report error codes
        override fun onError(utteranceId: String?) {
            utteranceId?.let { pending[it]?.complete(false) }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            log.w(TAG, "tts error $errorCode")
            utteranceId?.let { pending[it]?.complete(false) }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            utteranceId?.let { pending[it]?.complete(false) }
        }
    }

    /** Creates the engine. Call on the main thread; non-blocking (init completes asynchronously). */
    fun start() {
        if (tts != null) return
        val deferred = CompletableDeferred<Boolean>()
        ready = deferred
        appliedLanguage = null
        var created: TextToSpeech? = null
        created = TextToSpeech(app) { status ->
            val engine = created
            if (status == TextToSpeech.SUCCESS && engine != null && tts === engine) {
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                engine.setOnUtteranceProgressListener(progress)
                applyLanguage(engine)
                deferred.complete(true)
                onReady(true, engine.defaultEngine)
            } else {
                log.w(TAG, "TextToSpeech init failed: $status")
                deferred.complete(false)
                onReady(false, null)
            }
        }
        tts = created
    }

    /** Releases the engine. Call on the main thread. */
    fun stop() {
        val engine = tts ?: return
        tts = null
        ready.complete(false)
        ready = CompletableDeferred(false)
        pending.values.forEach { it.complete(false) }
        runCatching { engine.stop() }
        runCatching { engine.shutdown() }
        onReady(false, null)
    }

    override suspend fun speak(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        val ok = withTimeoutOrNull(INIT_TIMEOUT_MS) { ready.await() } ?: false
        if (!ok) return false
        for (part in TextSplitter.split(clean)) {
            if (!speakPart(part)) return false
        }
        return true
    }

    override fun earcon(kind: Earcon) = earcons.play(kind)

    private suspend fun speakPart(part: String): Boolean {
        val id = "glasses-${ids.incrementAndGet()}"
        val done = CompletableDeferred<Boolean>()
        pending[id] = done
        try {
            val queued = withContext(dispatchers.main) { enqueue(part, id) }
            if (!queued) return false
            val limit = max(MIN_UTTERANCE_MS, part.length * MS_PER_CHAR)
            return withTimeoutOrNull(limit) { done.await() } ?: false
        } catch (c: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable + dispatchers.main) { runCatching { tts?.stop() } }
            throw c
        } finally {
            pending.remove(id)
        }
    }

    /** Main thread. */
    private fun enqueue(part: String, id: String): Boolean {
        val engine = tts ?: return false
        engine.setSpeechRate(settings.value.speechRate.coerceIn(0.25f, 4f))
        applyLanguage(engine)
        return engine.speak(part, TextToSpeech.QUEUE_FLUSH, Bundle(), id) == TextToSpeech.SUCCESS
    }

    private fun applyLanguage(engine: TextToSpeech) {
        val tag = settings.value.language
        if (tag == appliedLanguage) return
        appliedLanguage = tag
        val result = runCatching { engine.setLanguage(Locale.forLanguageTag(tag)) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            log.w(TAG, "TTS language $tag unavailable ($result); using the engine default")
        }
    }

    private companion object {
        const val TAG = "GlassesTts"
        const val INIT_TIMEOUT_MS = 5_000L
        const val MIN_UTTERANCE_MS = 15_000L
        const val MS_PER_CHAR = 150L
    }
}
