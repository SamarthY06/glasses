package dev.openvalet.glasses.core

/** Everything the UI and the notification show about the session. Produced only by [reduce]. */
data class SessionState(
    val phase: Phase = Phase.Off,
    val link: LinkStatus = LinkStatus.Unpaired,
    val glasses: GlassesStatus = GlassesStatus.NotRegistered,
    val frameSource: FrameSourceKind? = null,
    val partial: String = "",
    val spokenText: String = "",
    val statusLine: String? = null,
    val lastTurn: TurnSummary? = null,
    /** Clock.elapsedMs() when "lost connection" was last spoken (rate limit: once per 60 s). */
    val lostSpokenAtMs: Long? = null,
)

sealed interface Phase {
    data object Off : Phase
    data object Idle : Phase
    data object Ready : Phase
    data class Listening(val turnId: String) : Phase
    data class Answering(
        val turnId: String,
        val transcript: String,
        val replied: Boolean = false,
        val interrupted: Boolean = false,
    ) : Phase
    data class Confirming(
        val turnId: String,
        val transcript: String,
        val questionId: String,
        val prompt: String,
        /** Clock.elapsedMs() after which the phone must stop listening for this answer. */
        val listenUntilMs: Long = 0,
    ) : Phase
}

/** The turn id of the open turn, or null when no turn is open. */
val Phase.turnId: String?
    get() = when (this) {
        is Phase.Listening -> turnId
        is Phase.Answering -> turnId
        is Phase.Confirming -> turnId
        else -> null
    }

data class TurnSummary(val turnId: String, val question: String, val answer: String, val outcome: String)
