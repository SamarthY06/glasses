package dev.openvalet.glasses.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/** A scriptable Glasses Adapter on MockWebServer: WebSocket upgrades, frame PUTs, health. */
class FakeAdapterServer {
    val server = MockWebServer()
    val upgrades = CopyOnWriteArrayList<RecordedRequest>()
    val sockets = CopyOnWriteArrayList<WebSocket>()
    /** (connection index, message) for every phone message. */
    val received = CopyOnWriteArrayList<Pair<Int, JsonObject>>()
    val closes = CopyOnWriteArrayList<Pair<Int, Int>>()
    val frames = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    val upgradeRejects = ConcurrentLinkedQueue<Int>()
    val frameCodes = ConcurrentLinkedQueue<Int>()
    /** Retry-After header sent with upgrade rejections, if set. */
    @Volatile var rejectRetryAfter: String? = null

    @Volatile var sessionId = "sess-0001-aaaa"
    @Volatile var backend = """{"state":"online","api":"1.3"}"""
    /** Called on hello; default answers with a welcome (replayed when the session matches). */
    @Volatile var onHello: (conn: Int, hello: JsonObject, ws: WebSocket) -> Unit = { _, hello, ws -> ws.send(welcome(hello)) }

    val port: Int get() = server.port

    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path == "/health" -> MockResponse().setBody(
                        """{"ok":true,"name":"glasses-adapter","adapter_version":"0.1.0","protocol":1}""",
                    )
                    path == "/v1/ws" -> {
                        upgrades += request
                        upgradeRejects.poll()?.let { code ->
                            val r = MockResponse().setResponseCode(code)
                            rejectRetryAfter?.let { r.setHeader("Retry-After", it) }
                            return r
                        }
                        val index = upgrades.size - 1
                        MockResponse().withWebSocketUpgrade(Listener(index))
                    }
                    path.startsWith("/v1/frames/") && request.method == "PUT" -> {
                        frames += path.removePrefix("/v1/frames/") to request.body.readByteArray()
                        val code = frameCodes.poll() ?: 201
                        MockResponse().setResponseCode(code).setBody("""{"turn_id":"x","bytes":1}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    fun shutdown() {
        runCatching { server.shutdown() }
    }

    fun welcome(hello: JsonObject, resume: String? = null, replayed: Int = 0): String {
        val r = resume ?: run {
            val res = hello["resume"] as? JsonObject
            when {
                res == null -> "none"
                res["session_id"]?.jsonPrimitive?.content == sessionId -> "replayed"
                else -> "reset"
            }
        }
        return """{"type":"welcome","seq":0,"protocol":1,"session_id":"$sessionId","adapter_version":"0.1.0",""" +
            """"resume":"$r","replayed":$replayed,"backend":$backend,"limits":{"max_ws_message_bytes":65536,""" +
            """"max_frame_bytes":2097152,"max_ask_text_chars":2000,"soft_timeout_ms":15000,"turn_timeout_ms":300000,""" +
            """"confirm_window_ms":10000}}"""
    }

    fun last(): WebSocket = sockets.last()

    fun messagesOfType(type: String): List<JsonObject> =
        received.map { it.second }.filter { it["type"]?.jsonPrimitive?.content == type }

    private inner class Listener(private val index: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets += webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val obj = ProtocolJson.parseToJsonElement(text).jsonObject
            received += index to obj
            if (obj["type"]?.jsonPrimitive?.content == "hello") onHello(index, obj, webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closes += index to code
            webSocket.close(1000, null)
        }
    }

    companion object {
        fun lastSeq(hello: JsonObject): Long? = (hello["resume"] as? JsonObject)?.get("last_seq")?.jsonPrimitive?.long
        fun protocol(hello: JsonObject): Int = hello["protocol"]!!.jsonPrimitive.int
    }
}
