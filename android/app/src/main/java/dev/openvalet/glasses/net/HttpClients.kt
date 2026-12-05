package dev.openvalet.glasses.net

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * OkHttp clients for the adapter. The bearer token is added by an interceptor on every request except
 * `GET /health` (so probing hosts never sends the token). Nothing here logs headers.
 */
class HttpClients(private val tokenProvider: () -> String?) {

    private val auth = Interceptor { chain ->
        val req = chain.request()
        val token = tokenProvider()
        if (token.isNullOrEmpty() || req.url.encodedPath == "/health" || req.header(AUTHORIZATION) != null) {
            chain.proceed(req)
        } else {
            chain.proceed(req.newBuilder().header(AUTHORIZATION, "Bearer $token").build())
        }
    }

    /** HTTP calls (frame PUT, health): connect 3 s, whole call 15 s. */
    val base: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor(auth)
        .build()

    /** The control WebSocket: protocol pings every 15 s, no read timeout. */
    val ws: OkHttpClient = base.newBuilder()
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
