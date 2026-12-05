package dev.openvalet.glasses.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val JPEG = "image/jpeg".toMediaType()

/** Suspends until the call completes; cancelling the coroutine cancels the call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, _, _ -> response.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
}

/** HTTP status that is not a success for a frame PUT. */
class HttpStatusException(val code: Int, val errorCode: String?) : IOException("HTTP $code${errorCode?.let { " $it" } ?: ""}")

/** Result of a frame PUT that the adapter accepted. */
enum class FramePutResult { CREATED, SAME, CONFLICT }

/**
 * `PUT /v1/frames/{turnId}` with the raw JPEG (PROTOCOL §5.1). 201 = stored, 200 = identical bytes were
 * already stored, 409 = different bytes for this id (kept as is; nothing to retry).
 * Throws [HttpStatusException] for other statuses and [IOException] for transport failures.
 */
suspend fun putFrame(client: OkHttpClient, baseUrl: String, turnId: String, jpeg: ByteArray): FramePutResult {
    val request = Request.Builder()
        .url("${baseUrl.trimEnd('/')}/v1/frames/$turnId")
        .put(jpeg.toRequestBody(JPEG))
        .build()
    client.newCall(request).await().use { resp ->
        return when (resp.code) {
            201 -> FramePutResult.CREATED
            200 -> FramePutResult.SAME
            409 -> FramePutResult.CONFLICT
            else -> throw HttpStatusException(resp.code, errorCodeOf(resp))
        }
    }
}

/** `GET /health` on one host. Returns null on any failure or if the server is not an Glasses Adapter. */
suspend fun health(client: OkHttpClient, host: String, port: Int, timeoutMs: Long): HealthInfo? {
    val quick = client.newBuilder()
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()
    val request = Request.Builder().url("http://${hostForUrl(host)}:$port/health").get().build()
    return try {
        withTimeoutOrNull(timeoutMs) {
            quick.newCall(request).await().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val info = ProtocolJson.decodeFromString(HealthInfo.serializer(), body)
                info.takeIf { it.ok && it.name == "glasses-adapter" }
            }
        }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        null
    }
}

/** Base URL for HTTP routes on [host]. */
fun httpBase(host: String, port: Int): String = "http://${hostForUrl(host)}:$port"

/** WebSocket URL of the control channel on [host]. */
fun wsUrl(host: String, port: Int): String = "ws://${hostForUrl(host)}:$port/v1/ws"

private fun hostForUrl(host: String): String = if (':' in host && !host.startsWith("[")) "[$host]" else host

private fun errorCodeOf(resp: Response): String? = try {
    resp.body?.string()?.let { ProtocolJson.decodeFromString(HttpErrorBody.serializer(), it).error }
} catch (e: Exception) {
    null
}
