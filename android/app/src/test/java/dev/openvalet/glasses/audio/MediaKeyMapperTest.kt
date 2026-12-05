package dev.openvalet.glasses.audio

import dev.openvalet.glasses.core.TriggerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaKeyMapperTest {
    @Test
    fun playPauseFamilyToggles() {
        assertEquals(TriggerKind.TOGGLE, MediaKeyMapper.map(79)) // HEADSETHOOK
        assertEquals(TriggerKind.TOGGLE, MediaKeyMapper.map(85)) // PLAY_PAUSE
        assertEquals(TriggerKind.TOGGLE, MediaKeyMapper.map(126)) // PLAY
        assertEquals(TriggerKind.TOGGLE, MediaKeyMapper.map(127)) // PAUSE
    }

    @Test
    fun nextInterrupts() {
        assertEquals(TriggerKind.INTERRUPT, MediaKeyMapper.map(87))
    }

    @Test
    fun otherKeysIgnored() {
        assertNull(MediaKeyMapper.map(88)) // PREVIOUS
        assertNull(MediaKeyMapper.map(24)) // VOLUME_UP
        assertNull(MediaKeyMapper.map(0))
    }

    @Test
    fun literalsMatchAndroidKeyEvent() {
        assertEquals(android.view.KeyEvent.KEYCODE_HEADSETHOOK, MediaKeyMapper.KEYCODE_HEADSETHOOK)
        assertEquals(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, MediaKeyMapper.KEYCODE_MEDIA_PLAY_PAUSE)
        assertEquals(android.view.KeyEvent.KEYCODE_MEDIA_NEXT, MediaKeyMapper.KEYCODE_MEDIA_NEXT)
        assertEquals(android.view.KeyEvent.KEYCODE_MEDIA_PLAY, MediaKeyMapper.KEYCODE_MEDIA_PLAY)
        assertEquals(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, MediaKeyMapper.KEYCODE_MEDIA_PAUSE)
    }
}
