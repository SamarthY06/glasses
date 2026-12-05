package dev.openvalet.glasses.core

/** Outputs of the reducer, executed by [TurnRunner]. */
sealed interface SessionEffect {
    data class BeginTurn(val turnId: String) : SessionEffect
    data class FinishListening(val turnId: String) : SessionEffect
    data class SendAsk(val turnId: String, val text: String, val confidence: Float?) : SessionEffect
    data class EnqueueSpeech(val turnId: String, val index: Int, val text: String) : SessionEffect
    data class ExpectChunks(val turnId: String, val chunks: Int, val fallbackText: String) : SessionEffect
    data class ListenForConfirm(val turnId: String, val questionId: String, val prompt: String, val listenMs: Long) :
        SessionEffect
    data class StopConfirmListening(val turnId: String) : SessionEffect
    data class SendAnswer(val turnId: String, val questionId: String, val text: String?, val approved: Boolean?) :
        SessionEffect
    /** A system line: appended to the current turn's queue, or spoken alone when no turn is open. */
    data class Speak(val text: String) : SessionEffect
    data class Earcon(val kind: dev.openvalet.glasses.core.Earcon) : SessionEffect
    data class CancelTurn(val turnId: String, val notifyAdapter: Boolean) : SessionEffect
    data class StartReplyTimer(val turnId: String, val ms: Long) : SessionEffect
    data class SendReset(val hard: Boolean) : SessionEffect
}
