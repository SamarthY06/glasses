package dev.openvalet.glasses.audio

import dev.openvalet.glasses.core.SttErrorKind

/** What [PhoneSpeechToText] does with one `RecognitionListener.onError` code. */
sealed interface SttErrorAction {
    /** Nothing (more) was heard: emit Final with the last partial (possibly empty). */
    data object EmptyFinal : SttErrorAction
    /** Busy or client error: destroy, recreate and retry once; fail with [kindIfExhausted] after that. */
    data class Recreate(val kindIfExhausted: SttErrorKind) : SttErrorAction
    /** The on-device recognizer cannot serve this request: use the network recognizer for the rest of the process and retry once. */
    data class SwitchToNetwork(val kindIfExhausted: SttErrorKind) : SttErrorAction
    data class Fail(val kind: SttErrorKind) : SttErrorAction
}

/**
 * Pure mapping of `android.speech.SpeechRecognizer.ERROR_*` codes (values copied as literals so
 * this file has no Android dependency).
 */
object SttErrorMapper {
    const val ERROR_NETWORK_TIMEOUT = 1
    const val ERROR_NETWORK = 2
    const val ERROR_AUDIO = 3
    const val ERROR_SERVER = 4
    const val ERROR_CLIENT = 5
    const val ERROR_SPEECH_TIMEOUT = 6
    const val ERROR_NO_MATCH = 7
    const val ERROR_RECOGNIZER_BUSY = 8
    const val ERROR_INSUFFICIENT_PERMISSIONS = 9
    const val ERROR_TOO_MANY_REQUESTS = 10
    const val ERROR_SERVER_DISCONNECTED = 11
    const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
    const val ERROR_LANGUAGE_UNAVAILABLE = 13
    const val ERROR_CANNOT_CHECK_SUPPORT = 14
    const val ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS = 15

    fun map(code: Int, onDevice: Boolean): SttErrorAction = when (code) {
        ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT -> SttErrorAction.EmptyFinal
        ERROR_RECOGNIZER_BUSY -> SttErrorAction.Recreate(SttErrorKind.BUSY)
        ERROR_CLIENT -> SttErrorAction.Recreate(SttErrorKind.OTHER)
        ERROR_INSUFFICIENT_PERMISSIONS -> SttErrorAction.Fail(SttErrorKind.NO_PERMISSION)
        ERROR_NETWORK_TIMEOUT -> SttErrorAction.Fail(SttErrorKind.TIMEOUT)
        ERROR_NETWORK, ERROR_SERVER -> SttErrorAction.Fail(SttErrorKind.NETWORK)
        ERROR_AUDIO -> SttErrorAction.Fail(SttErrorKind.AUDIO)
        ERROR_TOO_MANY_REQUESTS -> SttErrorAction.Fail(SttErrorKind.BUSY)
        ERROR_SERVER_DISCONNECTED ->
            if (onDevice) SttErrorAction.SwitchToNetwork(SttErrorKind.NETWORK) else SttErrorAction.Fail(SttErrorKind.NETWORK)
        ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE ->
            if (onDevice) SttErrorAction.SwitchToNetwork(SttErrorKind.UNAVAILABLE) else SttErrorAction.Fail(SttErrorKind.UNAVAILABLE)
        ERROR_CANNOT_CHECK_SUPPORT, ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS ->
            if (onDevice) SttErrorAction.SwitchToNetwork(SttErrorKind.OTHER) else SttErrorAction.Fail(SttErrorKind.OTHER)
        else -> SttErrorAction.Fail(SttErrorKind.OTHER)
    }
}
