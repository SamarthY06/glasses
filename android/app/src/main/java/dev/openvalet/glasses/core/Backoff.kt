package dev.openvalet.glasses.core

import kotlin.random.Random

/** Reconnect delays: 0.5, 1, 2, 4, 8, 15, then 30 s (cap), each with ±20 % jitter (PROTOCOL §7). */
class Backoff(
    private val stepsMs: List<Long> = DEFAULT_STEPS_MS,
    private val jitter: Double = 0.2,
    private val random: Random = Random.Default,
) {
    private var attempt = 0

    /** Delay before the next attempt; advances the schedule. */
    fun next(): Long {
        val base = stepsMs[minOf(attempt, stepsMs.lastIndex)]
        attempt++
        if (jitter <= 0.0) return base
        val factor = 1.0 + (random.nextDouble() * 2.0 - 1.0) * jitter
        return (base * factor).toLong().coerceAtLeast(0)
    }

    /** Number of delays handed out since the last [reset]. */
    val attempts: Int get() = attempt

    fun reset() {
        attempt = 0
    }

    companion object {
        val DEFAULT_STEPS_MS = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
    }
}
