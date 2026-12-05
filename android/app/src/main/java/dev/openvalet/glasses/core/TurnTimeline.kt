package dev.openvalet.glasses.core

/** Moments of one turn, in the order they normally happen. */
enum class TurnMark {
    PRESSED, ROUTE_READY, FRAME_CAPTURED, FRAME_UPLOADED, STT_FINAL, ASK_SENT, ACKED, STARTED,
    FIRST_SPEAK, FIRST_AUDIBLE, CONFIRM, REPLY, DRAINED,
}

/** Immutable view of a timeline for Diagnostics. [offsetsMs] are relative to [TurnMark.PRESSED]. */
data class TimelineSnapshot(
    val turnId: String,
    val startedAtMs: Long,
    val offsetsMs: Map<TurnMark, Long>,
    val outcome: String?,
)

/** Per-turn monotonic marks. Not thread-safe: used only on the orchestrator's dispatcher. */
class TurnTimeline(val turnId: String, private val clock: Clock) {
    private val startedWallMs = clock.nowMs()
    private val startMono = clock.elapsedMs()
    private val marks = LinkedHashMap<TurnMark, Long>()
    var outcome: String? = null
        private set

    init {
        marks[TurnMark.PRESSED] = 0
    }

    /** Records the first occurrence of [m]; later ones are ignored. Returns true if it was new. */
    fun mark(m: TurnMark): Boolean {
        if (marks.containsKey(m)) return false
        marks[m] = clock.elapsedMs() - startMono
        return true
    }

    fun has(m: TurnMark): Boolean = marks.containsKey(m)

    fun finish(outcome: String) {
        if (this.outcome == null) this.outcome = outcome
    }

    fun snapshot(): TimelineSnapshot = TimelineSnapshot(turnId, startedWallMs, LinkedHashMap(marks), outcome)
}
