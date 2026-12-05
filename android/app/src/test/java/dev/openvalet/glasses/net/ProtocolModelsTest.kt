package dev.openvalet.glasses.net

import dev.openvalet.glasses.core.BackendState
import dev.openvalet.glasses.core.SpeakSource
import dev.openvalet.glasses.core.TurnState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every example of every schema (the shared fixtures in protocol/schemas) decodes and re-encodes. */
class ProtocolModelsTest {
    private fun examples(schema: String): List<JsonObject> {
        val text = javaClass.classLoader!!.getResource(schema)?.readText()
            ?: error("$schema not on the test classpath (protocol/schemas is a test resource dir)")
        val root = ProtocolJson.parseToJsonElement(text).jsonObject
        return (root["examples"] as JsonArray).map { it.jsonObject }
    }

    private val serverSchemas = listOf(
        "welcome", "ack", "status", "speak", "confirm", "confirm_closed", "reply", "error", "pong", "backend_state",
    )
    private val clientSchemas = listOf("hello", "ask", "cancel", "answer", "reset", "ping")

    @Test fun `every server example decodes and re-encodes identically`() {
        var count = 0
        for (name in serverSchemas + "server_message") {
            for (ex in examples("$name.schema.json")) {
                val msg = decodeServer(ex.toString())
                assertNotNull("$name: $ex", msg)
                val back: JsonElement = ProtocolJson.parseToJsonElement(encodeServer(msg!!))
                assertEquals("$name round trip", ex, back)
                count++
            }
        }
        assertTrue(count >= 20)
    }

    @Test fun `every client example decodes and re-encodes identically`() {
        for (name in clientSchemas + "client_message") {
            for (ex in examples("$name.schema.json")) {
                val msg = ProtocolJson.decodeFromJsonElement(ClientMessage.serializer(), ex)
                val back = ProtocolJson.parseToJsonElement(encodeClient(msg))
                assertEquals("$name round trip", ex, back)
            }
        }
    }

    @Test fun `http bodies and pairing decode and re-encode`() {
        for (ex in examples("http_health_response.schema.json")) {
            val v = ProtocolJson.decodeFromJsonElement(HealthInfo.serializer(), ex)
            assertEquals(ex, ProtocolJson.encodeToJsonElement(HealthInfo.serializer(), v))
        }
        for (ex in examples("http_frame_put_response.schema.json")) {
            val v = ProtocolJson.decodeFromJsonElement(FramePutResponse.serializer(), ex)
            assertEquals(ex, ProtocolJson.encodeToJsonElement(FramePutResponse.serializer(), v))
        }
        for (ex in examples("http_error.schema.json")) {
            val v = ProtocolJson.decodeFromJsonElement(HttpErrorBody.serializer(), ex)
            assertEquals(ex, ProtocolJson.encodeToJsonElement(HttpErrorBody.serializer(), v))
        }
        for (ex in examples("pairing.schema.json")) {
            val v = ProtocolJson.decodeFromJsonElement(PairingInfo.serializer(), ex)
            assertEquals(ex, ProtocolJson.encodeToJsonElement(PairingInfo.serializer(), v))
        }
    }

    @Test fun `unknown type and malformed messages are skipped`() {
        assertNull(decodeServer("""{"type":"played","seq":3}"""))
        assertNull(decodeServer("""{"seq":3}"""))
        assertNull(decodeServer("""not json"""))
        assertNull(decodeServer("""[1,2]"""))
        assertNull(decodeServer("""{"type":"ack","seq":2}"""))
    }

    @Test fun `unknown fields are ignored`() {
        val m = decodeServer("""{"type":"ack","seq":2,"turn_id":"abcdefgh","duplicate":false,"future":{"x":1}}""")
        assertEquals(AckMsg(2, "abcdefgh", false), m)
    }

    @Test fun `unknown enum-like values never throw and map to UNKNOWN`() {
        val st = decodeServer("""{"type":"status","seq":1,"turn_id":"abcdefgh","state":"dreaming"}""") as StatusMsg
        assertEquals(TurnState.UNKNOWN, st.state.toTurnState())
        val sp = decodeServer("""{"type":"speak","seq":1,"turn_id":"abcdefgh","index":0,"text":"x","source":"radio"}""") as SpeakMsg
        assertEquals(SpeakSource.UNKNOWN, sp.source.toSpeakSource())
        val be = decodeServer("""{"type":"backend_state","seq":1,"backend":{"state":"sleeping"}}""") as BackendStateMsg
        assertEquals(BackendState.UNKNOWN, be.backend.toInfo().state)
        val er = decodeServer("""{"type":"error","seq":1,"code":"E_NEW","message":"m","retryable":false,"agent_kind":"alien"}""") as ErrorMsg
        assertEquals("E_NEW", er.code)
        assertEquals("alien", er.agentKind)
    }

    @Test fun `known mappings`() {
        assertEquals(TurnState.WAITING_DESKTOP, "waiting_desktop".toTurnState())
        assertEquals(SpeakSource.NARRATION, "narration".toSpeakSource())
        assertEquals(BackendState.INCOMPATIBLE, "incompatible".toBackendState())
    }

    @Test fun `client encoding leaves out absent optionals`() {
        val json = ProtocolJson.parseToJsonElement(encodeClient(AnswerMsg("abcdefgh", "q1", approved = false))).jsonObject
        assertEquals(setOf("type", "turn_id", "question_id", "approved"), json.keys)
        val reset = ProtocolJson.parseToJsonElement(encodeClient(ResetMsg())).jsonObject
        assertEquals(setOf("type"), reset.keys)
        val hello = ProtocolJson.parseToJsonElement(encodeClient(HelloMsg(deviceId = "d", deviceName = "n", appVersion = "1"))).jsonObject
        assertEquals("1", hello["protocol"].toString())
        assertNull(hello["resume"])
    }

    @Test fun `examples array exists for every message schema`() {
        (serverSchemas + clientSchemas).forEach {
            val text = javaClass.classLoader!!.getResource("$it.schema.json")!!.readText()
            assertTrue(it, ProtocolJson.parseToJsonElement(text).jsonObject["examples"]!!.jsonArray.isNotEmpty())
        }
    }
}
