package dev.openvalet.glasses.audio

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import dev.openvalet.glasses.core.Earcon
import dev.openvalet.glasses.core.Logger

/**
 * Short `ToneGenerator` tones. While the SCO route is up (communication mode) tones go to the
 * voice-call stream so they reach the glasses over SCO; otherwise the music stream (A2DP).
 * Non-blocking; never throws.
 */
internal class Earcons(context: Context, private val log: Logger) {
    private val app = context.applicationContext
    private val audio: AudioManager by lazy { app.getSystemService(AudioManager::class.java) }
    private val generators = HashMap<Int, ToneGenerator>()

    @Synchronized
    fun play(kind: Earcon) {
        try {
            val stream = if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }
            val generator = generators.getOrPut(stream) { ToneGenerator(stream, VOLUME) }
            val (tone, ms) = when (kind) {
                Earcon.LISTEN -> ToneGenerator.TONE_PROP_BEEP to 120
                Earcon.SENT -> ToneGenerator.TONE_PROP_ACK to 150
                Earcon.ERROR -> ToneGenerator.TONE_PROP_NACK to 250
            }
            generator.startTone(tone, ms)
        } catch (e: RuntimeException) {
            log.w(TAG, "earcon $kind failed", e)
        }
    }

    @Synchronized
    fun release() {
        generators.values.forEach { runCatching { it.release() } }
        generators.clear()
    }

    private companion object {
        const val TAG = "GlassesEarcons"
        const val VOLUME = 80
    }
}
