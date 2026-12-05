package dev.openvalet.glasses.net

import dev.openvalet.glasses.core.AdapterEvent
import dev.openvalet.glasses.core.AdapterUnavailableException
import dev.openvalet.glasses.core.AskRequest
import dev.openvalet.glasses.core.Backoff
import dev.openvalet.glasses.core.BackendState
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DisconnectReason
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSourceKind
import dev.openvalet.glasses.core.LinkStatus
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.AdapterEndpoint
import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class AdapterClientTest {
    private val token = "Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o"
    private val fake = FakeAdapterServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = CopyOnWriteArrayList<AdapterEvent>()
    private lateinit var settings: MutableStateFlow<GlassesSettings>
    private lateinit var client: AdapterClient
    private var collector: Job? = null

    private val dispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Default
        override val core = Dispatchers.Default.limitedParallelism(1)
        override val default = Dispatchers.Default
        override val io = Dispatchers.IO
    }
    private val clock = object : Clock {
        override fun nowMs() = System.currentTimeMillis()
        override fun elapsedMs() = System.nanoTime() / 1_000_000
    }
    private val log = object : Logger {
        override fun d(tag: String, msg: String) = Unit
        override fun i(tag: String, msg: String) = Unit
        override fun w(tag: String, msg: String, t: Throwable?) = Unit
        override fun e(tag: String, msg: String, t: Throwable?) = System.err.println("E/$tag $msg $t")
    }

    @Before fun up() {
        fake.start()
        settings = MutableStateFlow(GlassesSettings(endpoint = AdapterEndpoint(listOf("127.0.0.1"), fake.port, "test")))
        client = AdapterClient(
            http = HttpClients { token },
            settings = settings,
            deviceId = { "device-0001-aaaa" },
            hasToken = { true },
            networkAvailable = MutableStateFlow(true),
            deviceName = "Test phone",
            appVersion = "0.1.0",
            dispatchers = dispatchers,
            clock = clock,
            log = log,
            config = AdapterClientConfig(ackTimeoutMs = 300, askLinkWaitMs = 2_000, welcomeTimeoutMs = 2_000),
            backoff = Backoff(stepsMs = listOf(50, 100, 200), jitter = 0.0),
        )
        collector = scope.launch { client.events.collect { events += it } }
    }

    @After fun down() {
        client.stop()
        scope.cancel()
        fake.shutdown()
    }

    private fun waitFor(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) = runBlocking {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) fail("timed out waiting for $what")
            delay(10)
        }
    }

    private fun connect() {
        runBlocking { delay(50) } // let the collector subscribe
        client.start(scope)
        waitFor("connected") { client.link.value is LinkStatus.Connected }
    }

    private fun req(id: String, hasFrame: Boolean = false) = AskRequest(id, "what is this", hasFrame, null, "en-US", 0.9f)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 7, 7, 7)
    private fun frame() = EncodedFrame(jpeg, 4, 3, 1L, FrameSourceKind.GLASSES_STREAM)
    private fun asksFor(id: String) = fake.messagesOfType("ask").filter { it["turn_id"]!!.jsonPrimitive.content == id }

    @Test fun `connects with the bearer token and a hello`() {
        connect()
        val up = fake.upgrades.first()
        assertEquals("Bearer $token", up.getHeader("Authorization"))
        assertNull(up.getHeader("Origin"))
        val hello = fake.messagesOfType("hello").single()
        assertEquals("device-0001-aaaa", hello["device_id"]!!.jsonPrimitive.content)
        assertEquals("Test phone", hello["device_name"]!!.jsonPrimitive.content)
        assertEquals(1, FakeAdapterServer.protocol(hello))
        assertNull(hello["resume"])
        val link = client.link.value as LinkStatus.Connected
        assertEquals(BackendState.ONLINE, link.backend.state)
        assertEquals(300_000L, link.turnTimeoutMs)
        waitFor("backend event") { events.any { it is AdapterEvent.Backend } }
    }

    @Test fun `resume replays without duplicates`() {
        connect()
        val ws = fake.last()
        ws.send("""{"type":"ack","seq":1,"turn_id":"turn-0001-aaaa","duplicate":false}""")
        ws.send("""{"type":"speak","seq":2,"turn_id":"turn-0001-aaaa","index":0,"text":"One.","source":"answer"}""")
        waitFor("speak 0") { events.count { it is AdapterEvent.Speak } == 1 }
        fake.onHello = { _, hello, s ->
            s.send(fake.welcome(hello, replayed = 2))
            s.send("""{"type":"speak","seq":2,"turn_id":"turn-0001-aaaa","index":0,"text":"One.","source":"answer"}""")
            s.send("""{"type":"speak","seq":3,"turn_id":"turn-0001-aaaa","index":1,"text":"Two.","source":"answer"}""")
        }
        ws.close(1001, "restart")
        waitFor("second hello") { fake.messagesOfType("hello").size == 2 }
        val hello2 = fake.messagesOfType("hello")[1]
        assertEquals(2L, FakeAdapterServer.lastSeq(hello2))
        assertEquals("sess-0001-aaaa", (hello2["resume"] as kotlinx.serialization.json.JsonObject)["session_id"]!!.jsonPrimitive.content)
        waitFor("speak 1") { events.count { it is AdapterEvent.Speak } == 2 }
        runBlocking { delay(200) }
        assertEquals(listOf(0, 1), events.filterIsInstance<AdapterEvent.Speak>().map { it.index })
    }

    @Test fun `reset resends unfinished asks and the identical frame bytes`() = runBlocking {
        fake.onHello = { _, hello, s -> s.send(fake.welcome(hello)) }
        connect()
        val id = "turn-0002-aaaa"
        client.uploadFrame(id, frame())
        client.ask(req(id, hasFrame = true))
        waitFor("ask") { asksFor(id).size == 1 }
        fake.last().send("""{"type":"ack","seq":1,"turn_id":"$id","duplicate":false}""")
        fake.sessionId = "sess-0002-bbbb" // adapter restarted
        fake.last().close(1001, "restart")
        waitFor("resent ask") { asksFor(id).size == 2 }
        waitFor("re-PUT") { fake.frames.size == 2 }
        assertArrayEquals(fake.frames[0].second, fake.frames[1].second)
        assertEquals(id, fake.frames[1].first)
    }

    @Test fun `a failed PUT is retried with the same bytes`() = runBlocking {
        connect()
        fake.frameCodes += 500
        val id = "turn-0003-aaaa"
        try {
            client.uploadFrame(id, frame())
            fail("first attempt should throw")
        } catch (e: IOException) {
            assertTrue(e is HttpStatusException)
        }
        waitFor("retry") { fake.frames.size == 2 }
        assertArrayEquals(jpeg, fake.frames[1].second)
    }

    @Test fun `a turn error satisfies the ack wait`() = runBlocking {
        connect()
        val id = "turn-0004-aaaa"
        client.ask(req(id))
        waitFor("ask") { asksFor(id).size == 1 }
        fake.last().send(
            """{"type":"error","seq":1,"turn_id":"$id","code":"E_BACKEND_OFFLINE","message":"down","retryable":true}""",
        )
        waitFor("failed") { events.any { it is AdapterEvent.Failed && it.turnId == id } }
        delay(1_000)
        assertEquals(1, asksFor(id).size)
    }

    @Test fun `no ack in time resends the ask exactly once per connection`() = runBlocking {
        connect()
        val id = "turn-0005-aaaa"
        client.ask(req(id))
        waitFor("resend") { asksFor(id).size == 2 }
        delay(1_000)
        assertEquals(2, asksFor(id).size)
        assertEquals(asksFor(id)[0], asksFor(id)[1])
    }

    @Test fun `duplicate terminal messages are dropped`() {
        connect()
        val ws = fake.last()
        ws.send("""{"type":"reply","seq":1,"turn_id":"turn-0006-aaaa","text":"Hi.","chunks":1,"interrupted":false}""")
        ws.send("""{"type":"reply","seq":2,"turn_id":"turn-0006-aaaa","text":"Hi.","chunks":1,"interrupted":false}""")
        ws.send("""{"type":"error","seq":3,"turn_id":"turn-0006-aaaa","code":"E_CANCELLED","message":"x","retryable":false}""")
        ws.send("""{"type":"pong","seq":0,"nonce":1}""")
        waitFor("reply") { events.any { it is AdapterEvent.Reply } }
        runBlocking { delay(300) }
        assertEquals(1, events.count { it.turnId == "turn-0006-aaaa" })
    }

    @Test fun `terminal events are re-emitted to a new subscriber until consumed`() = runBlocking {
        connect()
        fake.last().send("""{"type":"reply","seq":1,"turn_id":"turn-0007-aaaa","text":"Hi.","chunks":0,"interrupted":false}""")
        waitFor("reply") { events.any { it is AdapterEvent.Reply } }
        collector?.cancel()
        delay(100)
        events.clear()
        collector = scope.launch { client.events.collect { events += it } }
        waitFor("re-emitted") { events.any { it is AdapterEvent.Reply } }
        client.consumed("turn-0007-aaaa")
        delay(100)
        collector?.cancel()
        delay(100)
        events.clear()
        collector = scope.launch { client.events.collect { events += it } }
        delay(300)
        assertTrue(events.none { it is AdapterEvent.Reply })
    }

    @Test fun `start is idempotent and stop closes with 1000`() {
        connect()
        client.start(scope)
        runBlocking { delay(200) }
        assertEquals(1, fake.upgrades.size)
        client.stop()
        client.stop()
        waitFor("close 1000") { fake.closes.any { it.second == 1000 } }
        assertEquals(LinkStatus.Disconnected(DisconnectReason.SHUTDOWN, null), client.link.value)
    }

    @Test fun `ask fails fast when the session is not running`() = runBlocking {
        try {
            client.ask(req("turn-0008-aaaa"))
            fail("expected AdapterUnavailableException")
        } catch (e: AdapterUnavailableException) {
            // expected
        }
    }

    @Test fun `two 401s stop reconnecting`() {
        fake.upgradeRejects += 401
        fake.upgradeRejects += 401
        client.start(scope)
        waitFor("auth stop") { client.link.value == LinkStatus.Disconnected(DisconnectReason.AUTH, null) }
        runBlocking { delay(500) }
        assertEquals(2, fake.upgrades.size)
    }

    @Test fun `429 waits for the lockout`() {
        fake.upgradeRejects += 429
        client.start(scope)
        waitFor("locked out") {
            (client.link.value as? LinkStatus.Disconnected)?.reason == DisconnectReason.LOCKED_OUT
        }
        assertEquals(60_000L, (client.link.value as LinkStatus.Disconnected).retryInMs)
    }

    @Test fun `429 with a short Retry-After uses it and is not a lockout`() {
        fake.rejectRetryAfter = "5"
        fake.upgradeRejects += 429
        client.start(scope)
        waitFor("short retry") {
            (client.link.value as? LinkStatus.Disconnected)?.retryInMs == 5_000L
        }
        assertEquals(DisconnectReason.NETWORK, (client.link.value as LinkStatus.Disconnected).reason)
    }

    @Test fun `close codes map to reasons`() {
        connect()
        fake.last().close(4409, "replaced")
        waitFor("superseded") { client.link.value == LinkStatus.Disconnected(DisconnectReason.SUPERSEDED, null) }
        runBlocking { delay(300) }
        assertEquals(1, fake.upgrades.size)

        client.connectNow()
        waitFor("reconnected") { client.link.value is LinkStatus.Connected && fake.upgrades.size == 2 }
        fake.last().close(4426, "protocol")
        waitFor("protocol") { client.link.value == LinkStatus.Disconnected(DisconnectReason.PROTOCOL, null) }

        client.connectNow()
        waitFor("reconnected 2") { client.link.value is LinkStatus.Connected && fake.upgrades.size == 3 }
        fake.last().close(4401, "rotated")
        waitFor("auth") { client.link.value == LinkStatus.Disconnected(DisconnectReason.AUTH, null) }

        client.connectNow()
        waitFor("reconnected 3") { client.link.value is LinkStatus.Connected && fake.upgrades.size == 4 }
        fake.last().close(1013, "overflow")
        waitFor("reconnect after 1013") { client.link.value is LinkStatus.Connected && fake.upgrades.size == 5 }
    }

    @Test fun `answer and reset are encoded per the schema`() {
        connect()
        client.answer("turn-0009-aaaa", "q_ab12", "yes go ahead", null)
        client.answer("turn-0009-aaaa", "q_ab12", null, false)
        client.reset(true)
        client.reset(false)
        client.cancel("turn-0009-aaaa")
        waitFor("messages") { fake.messagesOfType("reset").size == 2 && fake.messagesOfType("cancel").size == 1 }
        val answers = fake.messagesOfType("answer")
        assertEquals(setOf("type", "turn_id", "question_id", "text"), answers[0].keys)
        assertEquals("yes go ahead", answers[0]["text"]!!.jsonPrimitive.content)
        assertEquals(setOf("type", "turn_id", "question_id", "approved"), answers[1].keys)
        assertEquals("false", answers[1]["approved"]!!.jsonPrimitive.content)
        val resets = fake.messagesOfType("reset")
        assertEquals("true", resets[0]["hard"]!!.jsonPrimitive.content)
        assertEquals(setOf("type"), resets[1].keys)
    }

    @Test fun `ask encodes every field`() = runBlocking {
        connect()
        client.ask(AskRequest("turn-0010-aaaa", "hello", true, 1_764_950_401_250, "en-US", 0.5f))
        waitFor("ask") { asksFor("turn-0010-aaaa").isNotEmpty() }
        val a = asksFor("turn-0010-aaaa").first()
        assertEquals("hello", a["text"]!!.jsonPrimitive.content)
        assertEquals("true", a["has_frame"]!!.jsonPrimitive.content)
        assertEquals("1764950401250", a["frame_captured_at"]!!.jsonPrimitive.content)
        assertEquals("en-US", a["lang"]!!.jsonPrimitive.content)
        assertEquals("0.5", a["stt_confidence"]!!.jsonPrimitive.content)
    }

    @Test fun `unpaired settings stay Unpaired until an endpoint arrives`() {
        settings.value = GlassesSettings()
        client.start(scope)
        waitFor("unpaired") { client.link.value == LinkStatus.Unpaired }
        settings.value = GlassesSettings(endpoint = AdapterEndpoint(listOf("127.0.0.1"), fake.port, "test"))
        waitFor("connected") { client.link.value is LinkStatus.Connected }
    }

    @Test fun `backend_state updates the link`() {
        connect()
        fake.last().send("""{"type":"backend_state","seq":1,"backend":{"state":"offline","detail":"gone"}}""")
        waitFor("offline") {
            (client.link.value as? LinkStatus.Connected)?.backend?.state == BackendState.OFFLINE
        }
    }
}
