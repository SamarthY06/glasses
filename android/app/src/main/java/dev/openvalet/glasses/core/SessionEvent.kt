package dev.openvalet.glasses.core

/** Inputs of the reducer. Every turn-scoped event carries its turnId; events for another turn are ignored. */
sealed interface SessionEvent {
    data object Start : SessionEvent
    data object Stop : SessionEvent
    /** [atMs] = Clock.elapsedMs() when the trigger arrived. */
    data class Triggered(val trigger: Trigger, val atMs: Long = 0) : SessionEvent
    data class RouteReady(val turnId: String, val kind: InputRouteKind) : SessionEvent
    data class SttPartial(val turnId: String, val text: String) : SessionEvent
    data class SttFinal(val turnId: String, val text: String, val confidence: Float?) : SessionEvent
    data class SttFailed(val turnId: String, val kind: SttErrorKind) : SessionEvent
    data class FrameCaptured(val turnId: String, val source: FrameSourceKind?) : SessionEvent
    data class AskFailed(val turnId: String, val reason: String) : SessionEvent
    data class Adapter(val event: AdapterEvent) : SessionEvent
    data class SpeechDrained(val turnId: String) : SessionEvent
    data class ConfirmHeard(val turnId: String, val questionId: String, val text: String) : SessionEvent
    data class ConfirmSilent(val turnId: String, val questionId: String) : SessionEvent
    data class AnswerTapped(val approved: Boolean) : SessionEvent
    data class ReplyTimeout(val turnId: String) : SessionEvent
    /** [atMs] = Clock.elapsedMs() when the link changed. */
    data class LinkChanged(val link: LinkStatus, val atMs: Long = 0) : SessionEvent
    data class GlassesChanged(val status: GlassesStatus) : SessionEvent
    data class ResetRequested(val hard: Boolean) : SessionEvent
}
