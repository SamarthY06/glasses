package dev.openvalet.glasses.audio

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.Trigger
import dev.openvalet.glasses.core.TriggerKind
import dev.openvalet.glasses.core.TriggerOrigin
import dev.openvalet.glasses.core.TriggerSource
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Bluetooth media buttons (the glasses' tap) as triggers, through a `MediaSessionCompat("glasses")`
 * that claims PLAYING so the system routes buttons to it. No `MediaButtonReceiver`: the session is
 * active only between [start] and [stop] (the foreground service's lifetime). Disabled by the
 * `mediaButtons` setting.
 */
internal class MediaButtonTriggerSource(
    context: Context,
    private val settings: StateFlow<GlassesSettings>,
    private val log: Logger,
    private val onActiveChange: (Boolean) -> Unit,
) : TriggerSource {
    private val app = context.applicationContext
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val _triggers = MutableSharedFlow<Trigger>(extraBufferCapacity = 8)
    override val triggers: Flow<Trigger> = _triggers.asSharedFlow()

    // Main-thread confined.
    private var session: MediaSessionCompat? = null

    private val callback = object : MediaSessionCompat.Callback() {
        override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
            val event = IntentCompat.getParcelableExtra(mediaButtonEvent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return false
            val kind = MediaKeyMapper.map(event.keyCode) ?: return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) emit(kind)
            return true
        }

        // Reached only when a controller sends transport controls instead of key events.
        override fun onPlay() = emit(TriggerKind.TOGGLE)
        override fun onPause() = emit(TriggerKind.TOGGLE)
        override fun onSkipToNext() = emit(TriggerKind.INTERRUPT)
    }

    fun start() = onMain {
        if (session != null) return@onMain
        try {
            val s = MediaSessionCompat(app, SESSION_TAG)
            s.setCallback(callback, main)
            s.setMediaButtonReceiver(null)
            s.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT,
                    )
                    .setState(PlaybackStateCompat.STATE_PLAYING, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .build(),
            )
            s.isActive = true
            session = s
            onActiveChange(true)
        } catch (e: RuntimeException) {
            log.w(TAG, "media session unavailable", e)
            onActiveChange(false)
        }
    }

    fun stop() = onMain {
        val s = session ?: return@onMain
        session = null
        runCatching {
            s.isActive = false
            s.release()
        }
        onActiveChange(false)
    }

    private fun emit(kind: TriggerKind) {
        if (session == null || !settings.value.mediaButtons) return
        if (!_triggers.tryEmit(Trigger(kind, TriggerOrigin.MEDIA_BUTTON))) log.w(TAG, "trigger dropped: $kind")
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private companion object {
        const val TAG = "GlassesMediaButtons"
        const val SESSION_TAG = "glasses"
    }
}
