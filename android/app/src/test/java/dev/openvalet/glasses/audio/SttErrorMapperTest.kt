package dev.openvalet.glasses.audio

import dev.openvalet.glasses.audio.SttErrorMapper.map
import dev.openvalet.glasses.core.SttErrorKind
import org.junit.Assert.assertEquals
import org.junit.Test

class SttErrorMapperTest {
    @Test
    fun nothingHeardIsEmptyFinal() {
        assertEquals(SttErrorAction.EmptyFinal, map(SttErrorMapper.ERROR_NO_MATCH, false))
        assertEquals(SttErrorAction.EmptyFinal, map(SttErrorMapper.ERROR_SPEECH_TIMEOUT, true))
    }

    @Test
    fun busyAndClientRecreate() {
        assertEquals(SttErrorAction.Recreate(SttErrorKind.BUSY), map(SttErrorMapper.ERROR_RECOGNIZER_BUSY, false))
        assertEquals(SttErrorAction.Recreate(SttErrorKind.OTHER), map(SttErrorMapper.ERROR_CLIENT, true))
    }

    @Test
    fun onDeviceUnavailableSwitchesToNetwork() {
        for (code in listOf(11, 12, 13, 14, 15)) {
            assert(map(code, true) is SttErrorAction.SwitchToNetwork) { "code $code" }
        }
        assertEquals(SttErrorAction.SwitchToNetwork(SttErrorKind.UNAVAILABLE), map(SttErrorMapper.ERROR_LANGUAGE_UNAVAILABLE, true))
    }

    @Test
    fun networkRecognizerFailsInsteadOfSwitching() {
        assertEquals(SttErrorAction.Fail(SttErrorKind.NETWORK), map(SttErrorMapper.ERROR_SERVER_DISCONNECTED, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.UNAVAILABLE), map(SttErrorMapper.ERROR_LANGUAGE_NOT_SUPPORTED, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.OTHER), map(SttErrorMapper.ERROR_CANNOT_CHECK_SUPPORT, false))
    }

    @Test
    fun plainFailures() {
        assertEquals(SttErrorAction.Fail(SttErrorKind.NO_PERMISSION), map(SttErrorMapper.ERROR_INSUFFICIENT_PERMISSIONS, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.TIMEOUT), map(SttErrorMapper.ERROR_NETWORK_TIMEOUT, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.NETWORK), map(SttErrorMapper.ERROR_NETWORK, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.NETWORK), map(SttErrorMapper.ERROR_SERVER, true))
        assertEquals(SttErrorAction.Fail(SttErrorKind.AUDIO), map(SttErrorMapper.ERROR_AUDIO, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.BUSY), map(SttErrorMapper.ERROR_TOO_MANY_REQUESTS, false))
        assertEquals(SttErrorAction.Fail(SttErrorKind.OTHER), map(99, true))
    }
}
