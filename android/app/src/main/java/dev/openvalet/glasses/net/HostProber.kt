package dev.openvalet.glasses.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Probes every host in parallel (each limited to [timeoutMs]) and returns the first that answers, in
 * answer order, or null if none does (PROTOCOL §10).
 */
suspend fun pickHost(
    hosts: List<String>,
    port: Int,
    timeoutMs: Long = 1_000,
    probe: suspend (String) -> Boolean,
): String? {
    if (hosts.isEmpty()) return null
    return coroutineScope {
        val winner = CompletableDeferred<String?>()
        val jobs = hosts.distinct().map { host ->
            launch {
                val ok = try {
                    withTimeoutOrNull(timeoutMs) { probe(host) } == true
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    false
                }
                if (ok) winner.complete(host)
            }
        }
        val all = launch {
            jobs.joinAll()
            winner.complete(null)
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        all.cancel()
        result
    }
}
