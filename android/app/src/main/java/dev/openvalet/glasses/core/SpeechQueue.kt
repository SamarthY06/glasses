package dev.openvalet.glasses.core

/** One utterance. [index] is the adapter's `speak.index`, or null for a system line. */
data class SpeechItem(val index: Int?, val text: String)

/**
 * Pure ordered speech queue for one turn.
 *
 * Indexed chunks are handed out strictly in `index` order. A missing index blocks later ones until it
 * arrives or has been missing for [gapSkipMs], then it is skipped. System lines are spoken whenever no
 * in-order chunk is ready. A paused queue hands out nothing.
 */
class SpeechQueue(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val gapSkipMs: Long = 2_000,
) {
    private val pending = sortedMapOf<Int, String>()
    private val system = ArrayDeque<String>()
    private var head: SpeechItem? = null
    private var nextIndex = 0
    private var expected: Int? = null
    private var gapSince: Long? = null

    var paused: Boolean = false

    fun add(index: Int, text: String) {
        if (index < nextIndex || head?.index == index || pending.containsKey(index) || text.isBlank()) return
        pending[index] = text
    }

    fun addSystem(text: String) {
        if (text.isNotBlank()) system.addLast(text)
    }

    /** The turn's reply said [chunks] chunks were sent: indexes below it that never arrive become gaps. */
    fun expect(chunks: Int) {
        expected = chunks
    }

    fun next(): SpeechItem? {
        if (paused) return null
        head?.let {
            head = null
            return it
        }
        pending.remove(nextIndex)?.let { text ->
            gapSince = null
            return SpeechItem(nextIndex++, text)
        }
        if (system.isNotEmpty()) return SpeechItem(null, system.removeFirst())
        if (!hasGap()) {
            gapSince = null
            return null
        }
        val now = nowMs()
        val since = gapSince ?: now.also { gapSince = it }
        if (now - since < gapSkipMs) return null
        nextIndex = if (pending.isNotEmpty()) pending.firstKey() else expected ?: nextIndex
        gapSince = null
        return next()
    }

    /** Ms until a blocking gap will be skipped (call [next] then), or null if nothing is blocked. */
    fun msUntilGapSkip(): Long? {
        if (paused || head != null || !hasGap()) return null
        val since = gapSince ?: return gapSkipMs
        return (gapSkipMs - (nowMs() - since)).coerceAtLeast(0)
    }

    /** Put an interrupted item back so it is spoken first when the queue resumes. */
    fun requeueHead(item: SpeechItem) {
        head = item
    }

    /** Count of indexed chunks handed out and not requeued (0..n-1 done or skipped once it reaches n). */
    fun spokenThrough(): Int = head?.index ?: nextIndex

    /** True when nothing is waiting: no requeued item, no chunk, no system line. */
    fun isEmpty(): Boolean = head == null && pending.isEmpty() && system.isEmpty()

    fun clear() {
        pending.clear()
        system.clear()
        head = null
        nextIndex = 0
        expected = null
        gapSince = null
        paused = false
    }

    private fun hasGap(): Boolean =
        pending.isNotEmpty() || (expected?.let { nextIndex < it } ?: false)
}
