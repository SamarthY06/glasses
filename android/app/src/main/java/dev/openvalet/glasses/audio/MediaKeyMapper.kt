package dev.openvalet.glasses.audio

import dev.openvalet.glasses.core.TriggerKind

/**
 * Pure keycode → trigger mapping for Bluetooth media buttons (the glasses' touchpad tap arrives
 * as play/pause or headset-hook). Values are `android.view.KeyEvent.KEYCODE_*` copied as literals.
 */
object MediaKeyMapper {
    const val KEYCODE_HEADSETHOOK = 79
    const val KEYCODE_MEDIA_PLAY_PAUSE = 85
    const val KEYCODE_MEDIA_NEXT = 87
    const val KEYCODE_MEDIA_PLAY = 126
    const val KEYCODE_MEDIA_PAUSE = 127

    fun map(keyCode: Int): TriggerKind? = when (keyCode) {
        KEYCODE_HEADSETHOOK, KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_MEDIA_PLAY, KEYCODE_MEDIA_PAUSE -> TriggerKind.TOGGLE
        KEYCODE_MEDIA_NEXT -> TriggerKind.INTERRUPT
        else -> null
    }
}
