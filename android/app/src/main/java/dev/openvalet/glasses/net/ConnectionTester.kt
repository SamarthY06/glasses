package dev.openvalet.glasses.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Outcome of the Pair screen's "Test" button. */
sealed interface TestResult {
    data class Ok(val adapterVersion: String, val backendState: String, val backendDetail: String?) : TestResult
    data object Unreachable : TestResult
    data object NotAnAdapter : TestResult
    data object TokenRejected : TestResult
    data object LockedOut : TestResult
    data class Failed(val message: String) : TestResult
}

/**
 * Health check, then an authenticated hello with the token being tested (not the stored one), waiting for
 * `welcome`. The socket is closed with 1000 right after.
 */
suspend fun testAdapter(
    http: HttpClients,
    host: String,
    port: Int,
    token: String,
    deviceId: String,
    deviceName: String,
    appVersion: String,
    timeoutMs: Long = 5_000,
): TestResult {
    health(http.base, host, port, timeoutMs.coerceAtMost(2_000)) ?: return if (reachable(http, host, port)) {
        TestResult.NotAnAdapter
    } else {
        TestResult.Unreachable
    }
    val result = CompletableDeferred<TestResult>()
    val request = Request.Builder()
        .url(wsUrl(host, port))
        .header(HttpClients.AUTHORIZATION, "Bearer $token")
        .build()
    val ws = http.ws.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(encodeClient(HelloMsg(deviceId = deviceId, deviceName = deviceName, appVersion = appVersion)))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = decodeServer(text)
            if (msg is WelcomeMsg) {
                result.complete(TestResult.Ok(msg.adapterVersion, msg.backend.state, msg.backend.detail))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            result.complete(TestResult.Failed("closed $code $reason"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val r = when (response?.code) {
                401 -> TestResult.TokenRejected
                429 -> TestResult.LockedOut
                null -> TestResult.Failed(t.message ?: t.javaClass.simpleName)
                else -> TestResult.Failed("HTTP ${response.code}")
            }
            response?.close()
            result.complete(r)
        }
    })
    return try {
        withTimeoutOrNull(timeoutMs) { result.await() } ?: TestResult.Failed("no welcome within ${timeoutMs / 1000} s")
    } finally {
        ws.close(1000, "test done")
    }
}

private suspend fun reachable(http: HttpClients, host: String, port: Int): Boolean = try {
    withTimeoutOrNull(1_500) {
        http.base.newCall(Request.Builder().url("${httpBase(host, port)}/health").build()).await().use { true }
    } ?: false
} catch (e: Exception) {
    false
}
