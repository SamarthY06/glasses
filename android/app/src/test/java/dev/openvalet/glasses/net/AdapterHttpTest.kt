package dev.openvalet.glasses.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AdapterHttpTest {
    private val token = "Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o"
    private val server = MockWebServer()
    private val http = HttpClients { token }
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x10, 0x20)

    @Before fun up() = server.start()
    @After fun down() = server.shutdown()

    private val base get() = httpBase(server.hostName, server.port)

    @Test fun `PUT sends the jpeg with the bearer token`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"turn_id":"abcdefgh","bytes":5}"""))
        assertEquals(FramePutResult.CREATED, putFrame(http.base, base, "abcdefgh", jpeg))
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", req.method)
        assertEquals("/v1/frames/abcdefgh", req.path)
        assertEquals("image/jpeg", req.getHeader("Content-Type"))
        assertEquals("Bearer $token", req.getHeader("Authorization"))
        assertNull(req.getHeader("Origin"))
        assertArrayEquals(jpeg, req.body.readByteArray())
    }

    @Test fun `200 is same bytes, 409 is conflict`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"E_ID_CONFLICT","message":"x"}"""))
        assertEquals(FramePutResult.SAME, putFrame(http.base, base, "abcdefgh", jpeg))
        assertEquals(FramePutResult.CONFLICT, putFrame(http.base, base, "abcdefgh", jpeg))
    }

    @Test fun `other statuses throw with the error code`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(413).setBody("""{"error":"E_TOO_LARGE","message":"too big"}"""))
        try {
            putFrame(http.base, base, "abcdefgh", jpeg)
            fail("expected HttpStatusException")
        } catch (e: HttpStatusException) {
            assertEquals(413, e.code)
            assertEquals("E_TOO_LARGE", e.errorCode)
        }
    }

    @Test fun `health parses the adapter and never sends the token`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"name":"glasses-adapter","adapter_version":"0.1.0","protocol":1}"""))
        val info = health(http.base, server.hostName, server.port, 1_000)
        assertNotNull(info)
        assertEquals("0.1.0", info!!.adapterVersion)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/health", req.path)
        assertNull(req.getHeader("Authorization"))
    }

    @Test fun `health rejects other servers and failures`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"name":"something-else","adapter_version":"1","protocol":1}"""))
        assertNull(health(http.base, server.hostName, server.port, 1_000))
        server.enqueue(MockResponse().setResponseCode(500))
        assertNull(health(http.base, server.hostName, server.port, 1_000))
        server.enqueue(MockResponse().setBody("not json"))
        assertNull(health(http.base, server.hostName, server.port, 1_000))
        val port = server.port
        server.shutdown()
        assertNull(health(http.base, "127.0.0.1", port, 500))
    }

    @Test fun `urls bracket IPv6 hosts`() {
        assertEquals("ws://192.168.1.20:7717/v1/ws", wsUrl("192.168.1.20", 7717))
        assertEquals("http://[fe80::1]:7717", httpBase("fe80::1", 7717))
    }
}
